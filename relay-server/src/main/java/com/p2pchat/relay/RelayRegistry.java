package com.p2pchat.relay;

import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.model.PeerId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The relay server's actual logic: remembers which peer is on which live
 * connection (via onConnected, fired by RelayProtocol the moment a stream
 * activates — no separate REGISTER message needed, the connection itself
 * IS the registration), and forwards FORWARD-type frames to their target's
 * connection, relabeled as a DELIVER-type frame carrying the original sender.
 *
 * <p><b>A-1 update (pre-m6h-hardening-plan.md, Track A):</b> before this, a client that
 * disconnected and never came back left its dead controller in {@code registered} forever —
 * every later FORWARD to it would find a stale entry instead of correctly seeing "not currently
 * connected." {@link #onDisconnected} now removes it, using the 2-arg {@code Map.remove(key,
 * value)} form specifically so a disconnect signal that arrives late (after the same peer already
 * reconnected on a fresh controller) can't evict that newer, valid entry — it only removes the
 * mapping if it's still pointing at the exact controller that just closed.
 *
 * <p><b>Commit 4 (Track A-3): a {@code FORWARD} frame with no route no longer just drops.</b> It
 * used to; now it's handed to {@link RelaySpool#enqueue}, and {@link #onConnected} drains
 * whatever's queued for a peer the moment it (re)registers. Two things worth confirming precisely
 * rather than assuming, since they were exactly the kind of thing Track A-2 got wrong the first
 * time on the client side: the {@code sender} parameter this class's own {@link #onFrame} already
 * receives — unlike the client-side seam A-2 had to fix — genuinely is the true original sender
 * for a {@code FORWARD} frame, not some other identity, because the client sending it is directly
 * connected to this relay; and {@link RelayController#send} still gives no signal about whether a
 * write actually reached the wire, so "delete from the spool right after attempting the send" in
 * {@link #onConnected}'s drain is exactly as reliable as this class's live, never-spooled forward
 * path already was — not a new risk, the same one this whole relay has always carried.
 */
public class RelayRegistry implements RelayEventHandler {

    private static final Logger log = LoggerFactory.getLogger(RelayRegistry.class);

    /**
     * Live-forward frame payload ceiling: fits under {@link com.p2pchat.network.StreamFraming#MAX_FRAME_BYTES}
     * (2 MiB) minus RelayFrame header/extension overhead so 256 KiB–1 MiB encrypted file chunks forward
     * over live relay sessions while offline spooling enforces its own 64 KiB cap in {@link SqliteRelaySpool}.
     */
    public static final int DEFAULT_MAX_LIVE_FRAME_BYTES = (2 * 1024 * 1024) - 1024;
    public static final int DEFAULT_MAX_REGISTERED_PEERS = 2_000;
    private static final int MAX_QUEUED_LIVE_DURING_DRAIN = 1_000;

    private record PendingLiveForward(
            PeerId sender,
            String targetPeerId,
            byte[] payload,
            long clientTrackingId,
            RelayController senderController) {
    }

    private static final class DrainState {
        boolean draining;
        RelayController controller;
        final Deque<PendingLiveForward> queued = new ArrayDeque<>();
    }

    private final Map<String, RelayController> registered = new ConcurrentHashMap<>();
    private final Map<String, DrainState> drainStates = new ConcurrentHashMap<>();
    private final Object registrationGate = new Object();
    private final RelaySpool spool;
    private final int maxLiveFrameSizeBytes;
    private final int maxRegisteredPeers;
    private final AtomicLong rejectedOversizeCount = new AtomicLong();
    private final AtomicLong rejectedQuotaCount = new AtomicLong();
    private final AtomicLong rejectedPeerLimitCount = new AtomicLong();

    public RelayRegistry(RelaySpool spool) {
        this(spool, DEFAULT_MAX_LIVE_FRAME_BYTES, DEFAULT_MAX_REGISTERED_PEERS);
    }

    public RelayRegistry(RelaySpool spool, int maxLiveFrameSizeBytes, int maxRegisteredPeers) {
        this.spool = Objects.requireNonNull(spool, "spool must not be null");
        if (maxLiveFrameSizeBytes < 1 || maxRegisteredPeers < 1) {
            throw new IllegalArgumentException("maxLiveFrameSizeBytes and maxRegisteredPeers must be positive");
        }
        this.maxLiveFrameSizeBytes = maxLiveFrameSizeBytes;
        this.maxRegisteredPeers = maxRegisteredPeers;
    }

    public long rejectedOversizeCount() {
        return rejectedOversizeCount.get();
    }

    public long rejectedQuotaCount() {
        return rejectedQuotaCount.get();
    }

    public long rejectedPeerLimitCount() {
        return rejectedPeerLimitCount.get();
    }

    public int registeredPeerCount() {
        return registered.size();
    }

    int drainStateCount() {
        return drainStates.size();
    }

    @Override
    public void onConnected(PeerId peerId, RelayController controller) {
        String key = peerId.toString();
        RelayController previous;
        synchronized (registrationGate) {
            if (!registered.containsKey(key) && registered.size() >= maxRegisteredPeers) {
                rejectedPeerLimitCount.incrementAndGet();
                log.warn("registration rejected for {}: concurrent peer limit ({}) reached",
                        peerId, maxRegisteredPeers);
                try {
                    controller.close();
                } catch (RuntimeException ignored) {
                    // best-effort close when rejecting over-capacity registration
                }
                return;
            }
            previous = registered.put(key, controller);
        }
        if (previous != null) {
            log.info("reconnected (replaced active session): {} ({} peer(s) connected)",
                    peerId, registered.size());
            spoolQueuedForDisconnectedController(key, previous);
            if (previous != controller) {
                try {
                    previous.close();
                } catch (RuntimeException ignored) {
                    // best-effort cleanup of superseded stream
                }
            }
        } else {
            log.info("registered: {} ({} peer(s) connected)", peerId, registered.size());
        }
        DrainState state = drainStateFor(key);
        synchronized (state) {
            state.draining = true;
            state.controller = controller;
        }
        drainSpooledMessages(key, controller, state);
    }

    private void drainSpooledMessages(String targetPeerId, RelayController controller, DrainState state) {
        spool.fetchEligibleForDelivery(targetPeerId).whenComplete((messages, error) -> {
            if (error != null) {
                log.warn("failed to drain spooled messages for {}", targetPeerId, error);
                spoolQueuedForDisconnectedController(targetPeerId, controller);
                return;
            }
            int deliveredCount = 0;
            for (SpooledMessage message : messages) {
                if (registered.get(targetPeerId) != controller) {
                    log.info("peer {} disconnected or changed connection mid-drain — stopping spool flush",
                            targetPeerId);
                    spoolQueuedForDisconnectedController(targetPeerId, controller);
                    return;
                }
                try {
                    controller.send(new RelayFrame(
                            com.p2pchat.network.RelayFrameType.DELIVER,
                            message.senderPeerId(),
                            message.payload(),
                            message.id()));
                } catch (RuntimeException sendErr) {
                    log.warn("failed sending spooled message {} to {} mid-drain; aborting drain",
                            message.id(), targetPeerId, sendErr);
                    registered.remove(targetPeerId, controller);
                    spoolQueuedForDisconnectedController(targetPeerId, controller);
                    return;
                }
                spool.recordDeliveryAttempt(message.id()).exceptionally(ex -> {
                    log.warn("failed to record delivery attempt for spooled message {}", message.id(), ex);
                    return null;
                });
                deliveredCount++;
            }
            if (deliveredCount > 0) {
                log.info("delivered {} spooled message(s) to {} on reconnect (awaiting client ACK)",
                        deliveredCount, targetPeerId);
            }
            flushQueuedLiveFramesAfterDrain(targetPeerId, controller, state);
        });
    }

    private void flushQueuedLiveFramesAfterDrain(String targetPeerId, RelayController controller, DrainState state) {
        while (true) {
            List<PendingLiveForward> batch;
            synchronized (state) {
                if (state.controller != controller || registered.get(targetPeerId) != controller) {
                    spoolQueuedOnLockHeld(targetPeerId, state);
                    return;
                }
                if (state.queued.isEmpty()) {
                    state.draining = false;
                    return;
                }
                batch = new ArrayList<>(state.queued.size());
                while (!state.queued.isEmpty()) {
                    batch.add(state.queued.pollFirst());
                }
            }
            for (PendingLiveForward live : batch) {
                if (registered.get(targetPeerId) != controller) {
                    requeueOrSpool(targetPeerId, live);
                    continue;
                }
                deliverLiveFrame(live.sender(), targetPeerId, controller, live.payload(), live.clientTrackingId(),
                        live.senderController());
            }
        }
    }

    @Override
    public void onDisconnected(PeerId peerId, RelayController controller) {
        String key = peerId.toString();
        if (registered.remove(key, controller)) {
            log.info("disconnected: {} ({} peer(s) connected)", peerId, registered.size());
        }
        spoolQueuedForDisconnectedController(key, controller);
        discardDrainState(key);
    }

    /** Forgets a departed peer, so memory does not grow with every identity that ever connected. */
    private void discardDrainState(String key) {
        // Atomic with drainStateFor: a peer that has already reconnected keeps its state.
        drainStates.computeIfPresent(key, (ignored, state) -> {
            synchronized (state) {
                return !registered.containsKey(key) && state.queued.isEmpty() ? null : state;
            }
        });
    }

    @Override
    public void onFrame(PeerId sender, RelayFrame frame) {
        if (frame.type() == com.p2pchat.network.RelayFrameType.ACK) {
            if (frame.spoolId() <= 0) {
                return;
            }
            spool.deleteIfTarget(frame.spoolId(), sender.toString()).exceptionally(ex -> {
                log.warn("failed to delete acknowledged spool message {} for {}", frame.spoolId(), sender, ex);
                return false;
            });
            return;
        }
        if (frame.type() != com.p2pchat.network.RelayFrameType.FORWARD) {
            return;
        }
        if (frame.payload().length > maxLiveFrameSizeBytes) {
            long total = rejectedOversizeCount.incrementAndGet();
            log.warn("dropped oversize FORWARD frame ({} bytes > {}) from {} targeting {} (rejectedOversize={})",
                    frame.payload().length, maxLiveFrameSizeBytes, sender, frame.peerId(), total);
            return;
        }

        RelayController senderController = registered.get(sender.toString());
        String targetKey = frame.peerId();
        RelayController target = registered.get(targetKey);
        if (target == null) {
            spoolForward(sender, targetKey, frame.payload(), frame.spoolId(), senderController);
            return;
        }

        // Looked up, not created: a target that has just left must not be remembered again.
        DrainState state = drainStates.get(targetKey);
        if (state == null) {
            deliverLiveFrame(sender, targetKey, target, frame.payload(), frame.spoolId(), senderController);
            return;
        }
        synchronized (state) {
            if (state.draining && state.controller == target) {
                if (state.queued.size() >= MAX_QUEUED_LIVE_DURING_DRAIN) {
                    log.warn("F-8d drain buffer full for {}; dropping live frame", targetKey);
                    return;
                }
                state.queued.addLast(new PendingLiveForward(
                        sender, targetKey, frame.payload().clone(), frame.spoolId(), senderController));
                return;
            }
            // Deliver under DrainState order so live frames cannot overtake a simultaneous drain completion.
            deliverLiveFrame(sender, targetKey, target, frame.payload(), frame.spoolId(), senderController);
        }
    }

    private DrainState drainStateFor(String targetPeerId) {
        return drainStates.computeIfAbsent(targetPeerId, ignored -> new DrainState());
    }

    private void spoolQueuedForDisconnectedController(String targetPeerId, RelayController controller) {
        DrainState state = drainStates.get(targetPeerId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.controller == controller) {
                spoolQueuedOnLockHeld(targetPeerId, state);
            }
        }
    }

    private void spoolQueuedOnLockHeld(String targetPeerId, DrainState state) {
        state.draining = false;
        while (!state.queued.isEmpty()) {
            PendingLiveForward live = state.queued.pollFirst();
            spoolForward(live.sender(), targetPeerId, live.payload(), live.clientTrackingId(), live.senderController());
        }
    }

    private void requeueOrSpool(String targetPeerId, PendingLiveForward live) {
        spoolForward(live.sender(), targetPeerId, live.payload(), live.clientTrackingId(), live.senderController());
    }

    private void spoolForward(PeerId sender, String targetPeerId, byte[] payload,
                              long clientTrackingId, RelayController senderController) {
        spool.enqueueWithId(targetPeerId, sender.toString(), payload)
                .thenAccept(outcome -> {
                    logEnqueueResult(targetPeerId, outcome.result());
                    if (outcome.result() == EnqueueResult.ACCEPTED && senderController != null
                            && registered.get(sender.toString()) == senderController) {
                        senderController.send(RelayFrame.stored(targetPeerId, outcome.spoolId(), clientTrackingId));
                    }
                })
                .exceptionally(ex -> {
                    log.warn("failed to spool message for {}", targetPeerId, ex);
                    return null;
                });
    }

    private void deliverLiveFrame(PeerId sender, String targetPeerId, RelayController target,
                                  byte[] payload, long clientTrackingId, RelayController senderController) {
        target.send(new RelayFrame(
                com.p2pchat.network.RelayFrameType.DELIVER,
                sender.toString(),
                payload,
                RelayFrame.LIVE_DELIVERY_SPOOL_ID));
        if (senderController != null && registered.get(sender.toString()) == senderController) {
            senderController.send(RelayFrame.stored(
                    targetPeerId, RelayFrame.LIVE_DELIVERY_SPOOL_ID, clientTrackingId));
        }
        log.debug("forwarded {} bytes from {} to {}", payload.length, sender, targetPeerId);
    }

    private void logEnqueueResult(String targetPeerId, EnqueueResult result) {
        switch (result) {
            case ACCEPTED -> log.debug(
                    "no route to {} (not currently connected) — spooled for later delivery", targetPeerId);
            case REJECTED_QUOTA_EXCEEDED -> {
                long total = rejectedQuotaCount.incrementAndGet();
                log.warn("no route to {} and its spool quota is exhausted — dropped (rejectedQuota={})",
                        targetPeerId, total);
            }
            case REJECTED_MESSAGE_TOO_LARGE -> {
                long total = rejectedOversizeCount.incrementAndGet();
                log.warn("message for {} exceeds the spool's max frame size — dropped (rejectedOversize={})",
                        targetPeerId, total);
            }
        }
    }
}
