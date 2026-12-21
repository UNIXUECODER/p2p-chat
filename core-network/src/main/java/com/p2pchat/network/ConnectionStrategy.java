package com.p2pchat.network;

import com.p2pchat.model.PeerId;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * M3b: tries a direct connection first, falling back to a relay only if
 * that fails or times out — built entirely on primitives already proven
 * working (sendEnvelope from M2b, connectToRelay from M3a). No new
 * libp2p-specific protocol code needed here, which is why this milestone
 * genuinely needed less external verification than M2c or M3a: the pieces
 * being orchestrated are already known-correct, this is just the decision
 * logic on top of them.
 *
 * Always returns a status rather than sometimes throwing — a failure on
 * both paths returns UNREACHABLE rather than propagating an exception, so
 * a caller always gets a definitive answer to act on, never silent
 * ambiguity about what actually happened.
 *
 * <p><b>A-1 update (pre-m6h-hardening-plan.md, Track A):</b> the relay leg used to dial a brand
 * new connection per send and never close it (finding A-2) — real for every send, and a genuine
 * connection leak. The 3-arg constructor below adds an optional {@link RelaySession}: when
 * present, the relay leg reuses that persistent, already-reconnecting connection instead of
 * dialing its own. The original 2-arg constructor is untouched and behaves exactly as before —
 * every M3b/M6b call site that hasn't been wired to a {@code RelaySession} yet keeps the old
 * per-send-dial behaviour, not a "different, unproven path." {@link #send}'s own signature hasn't
 * changed at all: {@code relayMultiaddr} is still accepted (and still used by the legacy path),
 * just no longer needed to locate the connection when a session-backed instance is in play.
 */
public class ConnectionStrategy {

    private final PeerNetworkService network;
    private final long directTimeoutMillis;
    private final Supplier<RelaySession> relaySessionSupplier;
    private final PeerPathTracker pathTracker;

    public ConnectionStrategy(PeerNetworkService network, long directTimeoutMillis) {
        this(network, directTimeoutMillis, (RelaySession) null);
    }

    public ConnectionStrategy(PeerNetworkService network, long directTimeoutMillis, RelaySession relaySession) {
        this(network, directTimeoutMillis, () -> relaySession, new PeerPathTracker());
    }

    /**
     * A-4b constructor: resolves the currently active {@link RelaySession} dynamically on each send
     * so {@code RelayManager} failovers take effect without reconstructing {@code ConnectionStrategy}.
     */
    public ConnectionStrategy(PeerNetworkService network, long directTimeoutMillis,
                              Supplier<RelaySession> relaySessionSupplier) {
        this(network, directTimeoutMillis, relaySessionSupplier, new PeerPathTracker());
    }

    /** Full A-4b / F-10a constructor allowing shared/injected {@link PeerPathTracker}. */
    public ConnectionStrategy(PeerNetworkService network, long directTimeoutMillis,
                              Supplier<RelaySession> relaySessionSupplier, PeerPathTracker pathTracker) {
        this.network = Objects.requireNonNull(network, "network must not be null");
        this.directTimeoutMillis = directTimeoutMillis;
        this.relaySessionSupplier = relaySessionSupplier != null ? relaySessionSupplier : () -> null;
        this.pathTracker = pathTracker != null ? pathTracker : new PeerPathTracker();
    }

    public PeerPathTracker pathTracker() {
        return pathTracker;
    }

    /**
     * Attempts to reach a peer: direct first (when {@code directMultiaddr} is non-blank and
     * {@link #pathTracker} is not in a direct-failure backoff window), falling back to relay on
     * failure or backoff skip.
     */
    public ConnectivityStatus send(String directMultiaddr, String relayMultiaddr, String targetPeerId, byte[] data) {
        return send(directMultiaddr, relayMultiaddr, targetPeerId, data, RelayFrame.LIVE_DELIVERY_SPOOL_ID);
    }

    /** DR-10 overload passing {@code trackingId} to the relay on {@code FORWARD} for {@code STORED} correlation. */
    public ConnectivityStatus send(String directMultiaddr, String relayMultiaddr, String targetPeerId, byte[] data,
                                   long trackingId) {
        return sendInternal(directMultiaddr, relayMultiaddr, targetPeerId, data, true, trackingId);
    }

    /**
     * F-10c: direct-only attempt used when the peer belongs to a different relay so we do not
     * silently drop frames into our own mismatched relay spool.
     */
    public ConnectivityStatus sendDirectOnly(String directMultiaddr, String targetPeerId, byte[] data) {
        return sendInternal(directMultiaddr, null, targetPeerId, data, false, RelayFrame.LIVE_DELIVERY_SPOOL_ID);
    }

    private ConnectivityStatus sendInternal(String directMultiaddr, String relayMultiaddr,
                                            String targetPeerId, byte[] data, boolean allowRelayFallback,
                                            long trackingId) {
        boolean attemptedDirect = false;
        if (directMultiaddr != null && !directMultiaddr.isBlank()
                && (targetPeerId == null || pathTracker.shouldAttemptDirect(targetPeerId))) {
            attemptedDirect = true;
            long timeoutMs = targetPeerId != null
                    ? pathTracker.directDialTimeoutMillis(targetPeerId, directTimeoutMillis)
                    : directTimeoutMillis;
            try {
                network.sendEnvelope(directMultiaddr, data, timeoutMs);
                if (targetPeerId != null) {
                    pathTracker.recordDirectSuccess(targetPeerId);
                }
                return ConnectivityStatus.DIRECT;
            } catch (Exception directFailure) {
                // Direct didn't work — record failure backoff & fall through to relay below.
            }
        }

        ConnectivityStatus fallback = allowRelayFallback
                ? sendViaRelay(relayMultiaddr, targetPeerId, data, trackingId)
                : ConnectivityStatus.UNREACHABLE;
        if (targetPeerId != null) {
            PeerPathTracker.PathOutcome outcome = toOutcome(fallback);
            if (attemptedDirect) {
                pathTracker.recordDirectFailure(targetPeerId, outcome);
            } else {
                pathTracker.recordRelayOnly(targetPeerId, outcome);
            }
        }
        return fallback;
    }

    private ConnectivityStatus sendViaRelay(String relayMultiaddr, String targetPeerId, byte[] data, long trackingId) {
        RelaySession activeRelay = relaySessionSupplier.get();
        if (activeRelay != null && targetPeerId != null) {
            return activeRelay.send(targetPeerId, data, trackingId)
                    ? ConnectivityStatus.RELAYED : ConnectivityStatus.UNREACHABLE;
        }

        if (relayMultiaddr != null && targetPeerId != null) {
            try {
                RelayController relay = network.connectToRelay(relayMultiaddr, new RelayEventHandler() {
                    @Override
                    public void onConnected(PeerId peerId, RelayController controller) {
                    }

                    @Override
                    public void onFrame(PeerId sender, RelayFrame frame) {
                    }

                    @Override
                    public void onDisconnected(PeerId peerId, RelayController controller) {
                    }
                });
                try {
                    relay.send(new RelayFrame(RelayFrameType.FORWARD, targetPeerId, data, trackingId));
                } finally {
                    relay.close();
                }
                return ConnectivityStatus.RELAYED;
            } catch (Exception relayFailure) {
                return ConnectivityStatus.UNREACHABLE;
            }
        }

        return ConnectivityStatus.UNREACHABLE;
    }

    private static PeerPathTracker.PathOutcome toOutcome(ConnectivityStatus status) {
        return switch (status) {
            case DIRECT -> PeerPathTracker.PathOutcome.DIRECT;
            case RELAYED -> PeerPathTracker.PathOutcome.RELAYED;
            case UNREACHABLE -> PeerPathTracker.PathOutcome.UNREACHABLE;
        };
    }
}
