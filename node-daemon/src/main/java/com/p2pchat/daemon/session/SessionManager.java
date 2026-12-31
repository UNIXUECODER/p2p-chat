package com.p2pchat.daemon.session;

import com.p2pchat.crypto.EncryptedFrame;
import com.p2pchat.crypto.EncryptedFrameCodec;
import com.p2pchat.crypto.LibsignalSecureSessionService;
import com.p2pchat.crypto.SecureSessionService;
import com.p2pchat.daemon.crypto.ProvisionalIdentityStore;
import com.p2pchat.daemon.dispatch.ApplicationMessageRouter;
import com.p2pchat.daemon.dispatch.DispatchedMessage;
import com.p2pchat.daemon.send.OutboundMessageService;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.filetransfer.FileChunker;
import com.p2pchat.filetransfer.FileKey;
import com.p2pchat.filetransfer.wire.FileChunkPayload;
import com.p2pchat.filetransfer.wire.FileChunkRequestPayload;
import com.p2pchat.filetransfer.wire.FileOfferPayload;
import com.p2pchat.filetransfer.wire.FileTransferMessage;
import com.p2pchat.filetransfer.wire.FileTransferMessageCodec;
import com.p2pchat.messaging.HlcTimestamp;
import com.p2pchat.messaging.HybridLogicalClock;
import com.p2pchat.messaging.wire.ChatMessageCodec;
import com.p2pchat.messaging.wire.ChatMessagePayload;
import com.p2pchat.messaging.wire.ChatWireMessage;
import com.p2pchat.messaging.wire.DeliveryReceiptPayload;
import com.p2pchat.messaging.wire.HandshakeInitPayload;
import com.p2pchat.messaging.wire.HandshakeMessageCodec;
import com.p2pchat.messaging.wire.HandshakeResponsePayload;
import com.p2pchat.messaging.wire.HandshakeWireMessage;
import com.p2pchat.messaging.wire.ReadReceiptPayload;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.DeviceId;
import com.p2pchat.model.MultiaddrPeerIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.ConnectionStrategy;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.network.DialableAddressResolver;
import com.p2pchat.network.ForeignRelayPool;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.PeerPathTracker;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.network.RelayFrameType;
import com.p2pchat.network.RelaySession;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.Contact;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.OutboxEntry;
import com.p2pchat.storage.model.PeerRoute;

import org.signal.libsignal.protocol.DuplicateMessageException;
import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.UntrustedIdentityException;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.signal.libsignal.protocol.state.SignalProtocolStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Multi-peer encrypted session coordinator for {@code node-daemon}.
 *
 * <p>Owns inbound envelope processing (pre-decrypt peer blocklist gating, PQXDH / Double Ratchet
 * decryption under per-peer R-1 crypto locks, F-5 Ed25519 identity-binding verification via
 * {@link InboundIdentityQuarantine}, HLC drift checks, message-ID deduplication, and receipt
 * handling) and outbound delivery (atomic outbox persistence, direct-first + home-relay +
 * {@link ForeignRelayPool} cross-relay forwarding, and windowed AES-256-GCM file transfers via
 * {@link FileTransferHandler}).
 */
public final class SessionManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SessionManager.class);

    // pre-m6h-hardening-plan.md finding B-2: this build's honest, current capability list -- not
    // "relay-spool"/"groups"/"mls" from the audit's own illustrative list, since none of those
    // are real features yet. A future milestone adding one of those adds one string here, not a
    // wire-format change (see HandshakeInitPayload's own Javadoc on why the wire shape is an
    // open-ended Set<String>, not a closed enum).
    static final Duration DEFAULT_QUARANTINE_TTL = Duration.ofSeconds(60);
    static final int DEFAULT_MAX_QUARANTINED_MESSAGES_PER_PEER = 32;

    private static final Set<String> SUPPORTED_CAPABILITIES = Set.of("file-transfer", "identity-binding");

    private final PeerNetworkService network;
    private final StorageService storage;
    private final SessionRepair sessionRepair;
    private volatile Function<PeerId, CompletableFuture<RepairTarget>> repairTargetLookup;
    private volatile Runnable resendRequestedHook;
    private final SignalProtocolStore signalStore;
    private final FileTransferHandler fileTransferHandler;
    private final DaemonEventListener listener;
    private final ExecutorService inboundExecutor;
    private final ExecutorService eventExecutor;
    private final ExecutorService fileHashingExecutor;
    private final ScheduledExecutorService quarantineScheduler;

    // R-1: per-peer crypto lock ordering: peerCryptoLock -> SynchronizedSignalProtocolStore -> DB.
    private final ConcurrentHashMap<String, Object> peerCryptoLocks = new ConcurrentHashMap<>();

    // DR-4: peers from whom we have verified at least one inbound message/reply; until observed,
    // every outbound ChatMessagePayload carries this node's F-5 identity-binding signature.
    private final Set<String> peersWithVerifiedInboundReply = ConcurrentHashMap.newKeySet();
    private static final long RECEIPT_REPEAT_COOLDOWN_MILLIS = 60_000L;
    private static final int REPEATED_RECEIPTS = 20;
    private final ConcurrentHashMap<PeerId, Long> lastReceiptRepeat = new ConcurrentHashMap<>();

    // F-5 / DR-4: memory-only per-peer quarantine queue for messages received while the sender's
    // Signal identity is still provisional (accessed exclusively on single-threaded inboundExecutor).
    private final InboundIdentityQuarantine inboundQuarantine;

    // What each peer has told us it supports, keyed by PeerId.value(). Populated from either
    // direction of the B-2 handshake -- receiving an INIT records it (before replying), receiving
    // a RESPONSE records it (no further reply needed). Deliberately not persisted to storage: this
    // is live-session-negotiated state, re-established fresh every time a session is (re-)made,
    // same lifecycle as the session itself rather than the durable identity/message data storage
    // actually owns.
    private final Map<String, Set<String>> peerCapabilities = new ConcurrentHashMap<>();

    // Set once, at the end of start() -- see class Javadoc for why these can't be constructed
    // any earlier: the local libp2p peer id (and therefore the local SignalProtocolAddress and
    // this node's own HLC node id) isn't known until network.start() has actually returned.
    private volatile PeerId ownPeerId;
    private volatile String ownAddress;
    private volatile byte[] identityKeySeed;
    private volatile HybridLogicalClock clock;
    private volatile SecureSessionService sessions;
    // F-4: decides whether a received delivery/read receipt is believable before storage is touched.
    private volatile ReceiptProcessor receiptProcessor;
    // F-6: which peer-supplied addresses (handshake reply, delivery receipt, file chunk request)
    // this node may dial. Strict unless start() or a test hook says otherwise.
    private volatile DialPolicy dialPolicy = DialPolicy.strict(new DialPolicy.SystemLocalSubnets(), false);

    // A-1 update: also set in start(), not the constructor -- ConnectionStrategy needs to know
    // (at construction) whether a RelaySession backs it, and building one at all means dialing
    // out via `network`, which can't happen before network.start() has already brought the host
    // up. relaySession stays null for the 2-arg start() overload (no relay configured) -- see
    // both overloads below.
    private volatile ConnectionStrategy connectionStrategy;
    private volatile OutboundMessageService outbound;
    private volatile RelaySession relaySession;
    private volatile Supplier<RelaySession> relaySessionSupplier;
    private volatile boolean relayConfigured;
    // F-9: notified after decrypting a PreKeyMessage so PreKeyManager can top up OPKs asynchronously.
    private volatile Runnable preKeyConsumedHook;
    // F-8b: notified when a new Signal session becomes ready so OutboxWorker can flush queued messages.
    private volatile Runnable sessionEstablishedHook;
    // Supplies this node's display name and optional @handle to embed in outbound ChatMessagePayload DR-7 extensions.
    private volatile Supplier<LocalProfile> localProfileSupplier = () -> null;
    // Triggered asynchronously on inbound chats/file offers so verified @handles & names hydrate in the background.
    private volatile Consumer<PeerId> inboundPeerHydrationHook = ignored -> { };

    /** Outbound sender profile carried inside encrypted ChatMessagePayload DR-7 extensions. */
    public record LocalProfile(String displayName, String handle) {
    }
    // F-8c / DR-10: receives relay STORED frames (F-8b outbox correlation + test hook).
    private volatile Consumer<RelayFrame> storedAckHook;
    private final AtomicLong relayTrackingSeq = new AtomicLong(1L);
    private final ConcurrentHashMap<Long, String> pendingRelaySends = new ConcurrentHashMap<>();
    // F-6: optional route lookup so verified discovery addresses are preferred over embedded claims.
    private volatile Function<PeerId, PeerRoute> routeLookup;
    private volatile ForeignRelayPool foreignRelayPool;
    private volatile boolean closing = false;

    public SessionManager(PeerNetworkService network, StorageService storage, SignalProtocolStore signalStore,
                           FileTransferHandler fileTransferHandler) {
        this(network, storage, signalStore, fileTransferHandler, DaemonEventListener.NONE);
    }

    public SessionManager(PeerNetworkService network, StorageService storage, SignalProtocolStore signalStore,
                           FileTransferHandler fileTransferHandler, DaemonEventListener listener) {
        this.network = network;
        this.storage = storage;
        this.sessionRepair = storage != null ? new SessionRepair(storage, System::currentTimeMillis) : null;
        this.signalStore = signalStore;
        this.fileTransferHandler = fileTransferHandler;
        this.listener = listener;
        this.inboundExecutor = Executors.newSingleThreadExecutor();
        this.eventExecutor = Executors.newSingleThreadExecutor();
        this.fileHashingExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread thread = new Thread(r, "file-hashing-worker");
            thread.setDaemon(true);
            return thread;
        });
        this.quarantineScheduler = Executors.newSingleThreadScheduledExecutor();
        this.inboundQuarantine = new InboundIdentityQuarantine(
                this.quarantineScheduler,
                this.inboundExecutor,
                DEFAULT_QUARANTINE_TTL,
                DEFAULT_MAX_QUARANTINED_MESSAGES_PER_PEER);
    }

    /** What is needed to start a fresh session with a peer whose message could not be read. */
    public record RepairTarget(PreKeyBundle bundle, String directMultiaddr, String relayMultiaddr) {
    }

    /** Fetches the peer's current published pre-key bundle; may complete with {@code null}. */
    public void setRepairTargetLookup(Function<PeerId, CompletableFuture<RepairTarget>> lookup) {
        this.repairTargetLookup = lookup;
    }

    /** Runs after a peer's resend request has made queued messages due. */
    public void setResendRequestedHook(Runnable hook) {
        this.resendRequestedHook = hook;
    }

    public void setPreKeyConsumedHook(Runnable preKeyConsumedHook) {
        this.preKeyConsumedHook = preKeyConsumedHook;
    }

    /** F-8b: notified whenever a new Signal session is established (outbound or verified inbound). */
    public void setSessionEstablishedHook(Runnable sessionEstablishedHook) {
        this.sessionEstablishedHook = sessionEstablishedHook;
    }

    public void setLocalProfileSupplier(Supplier<LocalProfile> localProfileSupplier) {
        this.localProfileSupplier = localProfileSupplier != null ? localProfileSupplier : () -> null;
    }

    public void setInboundPeerHydrationHook(Consumer<PeerId> inboundPeerHydrationHook) {
        this.inboundPeerHydrationHook = inboundPeerHydrationHook != null ? inboundPeerHydrationHook : ignored -> { };
    }

    private void notifySessionEstablished() {
        Runnable hook = this.sessionEstablishedHook;
        if (hook != null) {
            hook.run();
        }
    }

    /** F-6: supplies verified discovery routes ({@code peer_routes}) to prefer over message-embedded addresses. */
    public void setRouteLookup(Function<PeerId, PeerRoute> routeLookup) {
        this.routeLookup = routeLookup;
        fileTransferHandler.setRouteLookup(routeLookup);
    }

    /**
     * Installs an outbound {@link ForeignRelayPool} so peers homed on a distinct relay receive
     * messages and file chunks seamlessly even when direct NAT traversal is unavailable.
     */
    public void setForeignRelayPool(ForeignRelayPool foreignRelayPool) {
        this.foreignRelayPool = foreignRelayPool;
    }

    /** F-10a: returns the recorded outbound path outcome for {@code peerId}, or {@code null} if unknown. */
    public PeerPathTracker.PathOutcome pathOutcomeFor(PeerId peerId) {
        ConnectionStrategy strategy = connectionStrategy;
        if (strategy == null || peerId == null) {
            return null;
        }
        PeerPathTracker.PeerPathStats stats = strategy.pathTracker().statsFor(peerId.value());
        return stats != null ? stats.lastOutcome() : null;
    }

    /**
     * Whether {@code peerId} has declared support for {@code capability} via a B-2 handshake.
     * Returns {@code false} for a peer that hasn't completed a handshake yet, not an exception —
     * "unknown" and "known not to support it" are deliberately indistinguishable to a caller,
     * since either way the answer to "can I use this capability with them" is the same: no. This
     * is the exact query method the audit named as the point of B-2 ("what makes M8 additive
     * rather than breaking") — a future M8 checks this before offering to start a group
     * conversation with a peer, rather than finding out by having the attempt fail.
     */
    public boolean peerSupports(PeerId peerId, String capability) {
        return peerCapabilities.getOrDefault(peerId.value(), Set.of()).contains(capability);
    }

    /**
     * Starts the network listener and finishes wiring this node's own identity-dependent state.
     * Blocks until the network is up (matching {@code PeerNetworkService.start(...)}'s own
     * convention), but everything after that — decrypting, dispatching, persisting — always
     * happens off this call's thread, on {@link #inboundExecutor}.
     *
     * <p>No relay configured — {@link #sendChatMessage}/{@link #sendFile}'s own {@code
     * relayMultiaddr} parameter still works exactly as before (the legacy per-send dial path, see
     * {@code ConnectionStrategy}), just without a persistent session backing it. Use the 3-arg
     * overload to get that.
     */
    public void start(int listenPort, byte[] identityKeySeed) {
        start(listenPort, identityKeySeed, (String) null);
    }

    /**
     * A-1 (pre-m6h-hardening-plan.md, Track A): same as {@link #start(int, byte[])}, plus a
     * persistent {@link RelaySession} to {@code relayMultiaddr} — reconnecting with backoff and
     * self-monitoring via keepalive for as long as this daemon runs, instead of {@code
     * ConnectionStrategy} dialing (and leaking) a fresh relay connection per send. Pass {@code
     * null} or blank for no relay at all, equivalent to calling the 2-arg overload.
     *
     * <p>A-2 update: relay-<i>received</i> messages now reach this class's decrypt/dispatch
     * pipeline too, not just outbound sends — see {@link #handleRelayDeliveredFrame} and this
     * class's own top Javadoc for the full reasoning. This overload is what wires that in; the
     * 2-arg overload has no relay at all, so there is nothing for it to receive from one.
     */
    public void start(int listenPort, byte[] identityKeySeed, String relayMultiaddr) {
        startCore(listenPort, identityKeySeed);
        if (relayMultiaddr != null && !relayMultiaddr.isBlank()) {
            this.relayConfigured = true;
            this.relaySession = new RelaySession(network, relayMultiaddr, relayDownstreamHandler(),
                    () -> emit(listener::onNetworkStatusChanged));
            this.relaySession.setStoredAckHandler(this::handleStoredAck);
            // A-4c: first dial happens off this thread, so a dead relay cannot hang startup.
            this.relaySession.connectAsync();
            this.relaySessionSupplier = () -> relaySession;
            this.connectionStrategy = new ConnectionStrategy(network, 5_000, this::currentRelaySession);
        } else {
            this.relayConfigured = false;
            this.relaySessionSupplier = () -> null;
            this.connectionStrategy = new ConnectionStrategy(network, 5_000);
        }
        finishStart();
    }

    /**
     * A-4b: starts the daemon listener and crypto/transfer subsystems using an externally managed
     * active-{@link RelaySession} supplier (typically {@code RelayManager::activeSession}) so relay
     * failover updates outbound routing, ACKs, and connectivity status live.
     */
    public void start(int listenPort, byte[] identityKeySeed, Supplier<RelaySession> relaySessionSupplier) {
        startCore(listenPort, identityKeySeed);
        if (relaySessionSupplier != null) {
            this.relayConfigured = true;
            this.relaySessionSupplier = relaySessionSupplier;
            this.connectionStrategy = new ConnectionStrategy(network, 5_000, this::currentRelaySession);
        } else {
            this.relayConfigured = false;
            this.relaySessionSupplier = () -> null;
            this.connectionStrategy = new ConnectionStrategy(network, 5_000);
        }
        finishStart();
    }

    private void startCore(int listenPort, byte[] identityKeySeed) {
        network.start(listenPort, identityKeySeed, this::handleInboundEnvelope);

        this.identityKeySeed = identityKeySeed != null ? identityKeySeed.clone() : null;
        this.ownAddress = DialableAddressResolver.resolve(network.listenAddresses());
        String ownPeerIdValue = extractPeerId(ownAddress);
        this.ownPeerId = PeerId.of(ownPeerIdValue);
        this.clock = new HybridLogicalClock(ownPeerIdValue);
        this.receiptProcessor = newReceiptProcessor();
        this.sessions = new LibsignalSecureSessionService(signalStore, new SignalProtocolAddress(ownPeerIdValue, 1));
    }

    private void finishStart() {
        this.outbound = new OutboundMessageService(connectionStrategy, Duration.ofSeconds(15));

        // See FileTransferHandler.EncryptAndSend's own Javadoc for why this is a functional
        // interface rather than handing DefaultFileTransferHandler `sessions`/`outbound`
        // directly. This lambda is the one place those two concrete, libsignal/jvm-libp2p-typed
        // collaborators actually meet the file-transfer handler's narrower, decoupled seam.
        fileTransferHandler.attach(this::encryptAndSendFileTransferMessage, ownPeerId, ownAddress);

        // F-6: strict. -Dp2pchat.allowLoopbackDials=true is a development escape hatch for two
        // daemons on one machine with no LAN (the advertised address then falls back to
        // 127.0.0.1); it allows loopback only -- every other refused class stays refused.
        boolean allowLoopback = Boolean.getBoolean("p2pchat.allowLoopbackDials");
        if (allowLoopback) {
            log.warn("p2pchat.allowLoopbackDials is set -- peer-supplied loopback addresses will be dialed (development only)");
        }
        this.dialPolicy = DialPolicy.strict(new DialPolicy.SystemLocalSubnets(), allowLoopback);
        fileTransferHandler.setDialPolicy(dialPolicy);
    }

    /** Returns the downstream handler feeding relay {@code DELIVER} frames into this session manager. */
    public RelayEventHandler relayDownstreamHandler() {
        return new RelayEventHandler() {
            @Override
            public void onConnected(PeerId peerId, RelayController controller) {
                // RelaySession's InternalHandler owns controller registration & reconnect bookkeeping.
            }

            @Override
            public void onFrame(PeerId relayPeerId, RelayFrame frame) {
                handleRelayDeliveredFrame(frame);
            }

            @Override
            public void onDisconnected(PeerId peerId, RelayController controller) {
                // RelaySession's InternalHandler owns disconnect bookkeeping.
            }
        };
    }

    /** Delivers relay {@code STORED} acknowledgements (DR-10) to persisted outbox state and any hook. */
    public void handleStoredAck(RelayFrame frame) {
        long trackingId = RelayFrame.trackingIdOfStored(frame);
        if (trackingId > 0) {
            String trackedMessageId = pendingRelaySends.remove(trackingId);
            // A live forward is acknowledged with spoolId 0: the relay saved nothing, so the
            // outbox must keep its resends until the recipient's delivery receipt arrives.
            boolean spooled = frame.spoolId() > RelayFrame.LIVE_DELIVERY_SPOOL_ID;
            if (spooled && trackedMessageId != null && storage != null && !closing) {
                try {
                    inboundExecutor.submit(() -> {
                        if (closing) {
                            return;
                        }
                        try {
                            storage.markOutboxRelayStored(trackedMessageId);
                        } catch (Exception e) {
                            log.warn("failed to persist relay STORED for {}", trackedMessageId, e);
                        }
                    });
                } catch (RejectedExecutionException ignored) {
                    // shutting down
                }
            }
        }
        Consumer<RelayFrame> hook = storedAckHook;
        if (hook != null) {
            hook.accept(frame);
        }
    }

    void awaitPendingInboundAndAckTasksForTesting() throws Exception {
        inboundExecutor.submit(() -> { }).get(5, TimeUnit.SECONDS);
    }

    public PeerId localPeerId() {
        requireStarted();
        return ownPeerId;
    }

    public boolean hasSession(PeerId peerId) {
        requireStarted();
        return hasVerifiedSession(new SignalProtocolAddress(peerId.value(), 1));
    }

    // An identity first seen on an inbound message stays "provisional" until its F-5 binding
    // checks out. A relay can create one under any peer's name, so nothing may be encrypted to it.

    private boolean isUnverified(SignalProtocolAddress remote) {
        return signalStore instanceof ProvisionalIdentityStore store && store.isIdentityProvisional(remote);
    }

    private boolean hasVerifiedSession(SignalProtocolAddress remote) {
        return signalStore.containsSession(remote) && !isUnverified(remote);
    }

    /** Starts a session from a published bundle, first discarding any unverified one. */
    private void establishVerifiedSession(SignalProtocolAddress remote, PreKeyBundle bundle) throws Exception {
        if (isUnverified(remote)) {
            log.warn("discarding an unverified session for {} in favour of the published key", remote.getName());
            ((ProvisionalIdentityStore) signalStore).deleteIdentityAndSessionIfProvisional(remote);
            inboundExecutor.submit(() -> inboundQuarantine.remove(remote.getName()));
        }
        sessions.establishSession(remote, bundle);
    }

    private EncryptedFrame encryptVerified(SignalProtocolAddress remote, byte[] plaintext) throws Exception {
        if (isUnverified(remote)) {
            throw new IllegalStateException("refusing to encrypt to an unverified identity");
        }
        return sessions.encrypt(remote, plaintext);
    }

    /** Returns this daemon's own serialized Signal IdentityKey public bytes, or {@code null} in keyless test harnesses. */
    public byte[] localSignalIdentityKeyBytes() {
        if (signalStore == null) {
            return null;
        }
        var kp = signalStore.getIdentityKeyPair();
        return kp != null ? kp.getPublicKey().serialize() : null;
    }

    /** Returns the pinned Signal IdentityKey public bytes for {@code peerId}, or {@code null} if no session/identity exists yet. */
    public byte[] remoteSignalIdentityKeyBytes(PeerId peerId) {
        if (signalStore == null || peerId == null) {
            return null;
        }
        IdentityKey key = signalStore.getIdentity(new SignalProtocolAddress(peerId.value(), 1));
        return key != null ? key.serialize() : null;
    }

    /**
     * Sends a chat message to {@code targetPeerId}. {@code bundleIfNoSessionYet} is required for
     * genuine first contact with a peer — with no discovery (M6f) built yet, the caller supplies
     * it explicitly, same as every M5c/M5d demo's {@code -Pbundlefile} already required. Safe to
     * pass even when a session already exists — {@link #hasSession} is checked internally, so a
     * bundle supplied "just in case" is never used to redundantly (and incorrectly) re-establish
     * an existing session.
     *
     * @return a future that always resolves to a {@link ChatSendResult}, never completes
     *         exceptionally — extending {@link OutboundMessageService}'s own stated guarantee to
     *         cover the crypto/storage steps this method adds in front of it, not just the send.
     *         M6g-4 update: previously returned a bare {@link ConnectivityStatus}; see {@link
     *         ChatSendResult}'s own Javadoc for why that changed and what its {@code messageId}
     *         field does and does not guarantee.
     */
    /** Outcome of a single encrypted wire send attempt, shared by {@code sendChatMessage} and {@code OutboxWorker}. */
    record ChatWireSendResult(ConnectivityStatus status, SendFailureReason failureReason) {
    }

    /**
     * Explicitly resets pinned Signal identity and session state for {@code peerId}, clearing
     * contact verification and stale cached pre-key bundle watermarks so a fresh PQXDH handshake
     * can succeed after a peer device reinstall or key rotation.
     */
    public boolean resetPeerSession(PeerId peerId) {
        requireStarted();
        if (peerId == null) {
            throw new IllegalArgumentException("peerId must not be null");
        }
        SignalProtocolAddress remote = new SignalProtocolAddress(peerId.value(), 1);
        boolean cleared = false;
        synchronized (cryptoLockFor(peerId.value())) {
            if (signalStore instanceof ProvisionalIdentityStore provisionalStore) {
                cleared = provisionalStore.deleteIdentityAndSession(remote);
            } else if (signalStore != null) {
                cleared = signalStore.containsSession(remote);
                signalStore.deleteAllSessions(peerId.value());
            }
            peersWithVerifiedInboundReply.remove(peerId.value());
            peerCapabilities.remove(peerId.value());
        }
        inboundExecutor.submit(() -> inboundQuarantine.remove(peerId.value()));
        if (storage != null) {
            storage.setContactVerified(peerId, false);
            storage.clearPeerPreKeyBundle(peerId);
        }
        emit(listener::onNetworkStatusChanged);
        return cleared;
    }

    public CompletableFuture<ChatSendResult> sendChatMessage(PeerId targetPeerId, String directMultiaddr,
                                                              String relayMultiaddr, PreKeyBundle bundleIfNoSessionYet,
                                                              String conversationId, String text) {
        return sendChatMessage(targetPeerId, directMultiaddr, relayMultiaddr, bundleIfNoSessionYet,
                conversationId, text, null);
    }

    public CompletableFuture<ChatSendResult> sendChatMessage(PeerId targetPeerId, String directMultiaddr,
                                                              String relayMultiaddr, PreKeyBundle bundleIfNoSessionYet,
                                                              String conversationId, String text,
                                                              String replyToMessageId) {
        requireStarted();
        if (replyToMessageId != null) {
            UUID.fromString(replyToMessageId);
        }
        if (storage != null && storage.isPeerBlocked(targetPeerId)) {
            return CompletableFuture.completedFuture(
                    new ChatSendResult(null, ConnectivityStatus.UNREACHABLE, SendFailureReason.PEER_BLOCKED.name()));
        }
        String messageId = UUID.randomUUID().toString();
        HlcTimestamp timestamp = clock.now();
        String timestampStr = timestamp.toString();
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        long createdAt = System.currentTimeMillis();

        // F-8a: persist conversation, SENDING message, and outbox row atomically BEFORE session establish or send.
        try {
            storage.runInTransaction(() -> {
                storage.saveConversation(new Conversation(
                        conversationId, ConversationType.DIRECT, targetPeerId.value(), createdAt));
                storage.saveMessage(new Message(
                        messageId, conversationId, ownPeerId, DeviceId.DEFAULT, timestampStr,
                        "text/plain", content, DeliveryState.SENDING, createdAt, replyToMessageId));
                storage.saveOutboxEntry(new OutboxEntry(
                        messageId, targetPeerId, 0, createdAt, null, false, 0, createdAt));
                return null;
            });
        } catch (Exception storageError) {
            log.error("send failed for peer {} messageId {} reason={}",
                    targetPeerId, messageId, SendFailureReason.STORAGE, storageError);
            emit(() -> listener.onDeliveryStateChanged(
                    messageId, DeliveryState.FAILED, SendFailureReason.STORAGE.name()));
            return CompletableFuture.completedFuture(
                    new ChatSendResult(messageId, ConnectivityStatus.UNREACHABLE, SendFailureReason.STORAGE.name()));
        }

        return encryptAndSendChatWire(
                messageId, targetPeerId, conversationId, timestamp, content, replyToMessageId,
                directMultiaddr, relayMultiaddr, bundleIfNoSessionYet)
                .thenApply(outcome -> {
                    long now = System.currentTimeMillis();
                    if (outcome.status() == ConnectivityStatus.UNREACHABLE) {
                        SendFailureReason reason = outcome.failureReason() != null
                                ? outcome.failureReason()
                                : SendFailureReason.UNREACHABLE;
                        safeUpdateDeliveryState(messageId, DeliveryState.FAILED);
                        long nextAttemptAt = reason == SendFailureReason.UNTRUSTED_IDENTITY
                                ? Long.MAX_VALUE
                                : now + OutboxWorker.FIRST_RETRY_DELAY_MS;
                        safeUpdateOutboxAttempt(messageId, 1, nextAttemptAt, reason.name(), 0);
                        emit(() -> listener.onDeliveryStateChanged(
                                messageId, DeliveryState.FAILED, reason.name()));
                        return new ChatSendResult(messageId, ConnectivityStatus.UNREACHABLE, reason.name());
                    }
                    safeUpdateDeliveryState(messageId, DeliveryState.SENT);
                    safeUpdateOutboxAttempt(
                            messageId, 1, now + OutboxWorker.DEFAULT_SENT_RESEND_DELAYS.get(0).toMillis(), null, 0);
                    return new ChatSendResult(messageId, outcome.status());
                });
    }

    /**
     * F-8b / DR-3: re-encrypts fresh ciphertext preserving the original {@code messageId} and
     * {@code hlcTimestamp}, returning the typed outcome without writing storage directly.
     */
    CompletableFuture<ChatWireSendResult> resendPersistedChatMessage(
            Message persistedMessage, PeerId targetPeerId,
            String directMultiaddr, String relayMultiaddr, PreKeyBundle bundleIfNoSessionYet) {
        requireStarted();
        if (storage != null && storage.isPeerBlocked(targetPeerId)) {
            return CompletableFuture.completedFuture(
                    new ChatWireSendResult(ConnectivityStatus.UNREACHABLE, SendFailureReason.PEER_BLOCKED));
        }
        try {
            HlcTimestamp originalTimestamp = HlcTimestamp.parse(persistedMessage.hlcTimestamp());
            return encryptAndSendChatWire(
                    persistedMessage.messageId(), targetPeerId, persistedMessage.conversationId(),
                    originalTimestamp, persistedMessage.plaintext(), persistedMessage.replyToMessageId(),
                    directMultiaddr, relayMultiaddr, bundleIfNoSessionYet);
        } catch (Exception e) {
            log.warn("resend failed for peer {} messageId {} reason={}",
                    targetPeerId, persistedMessage.messageId(), SendFailureReason.ENCRYPT_FAILED, e);
            return CompletableFuture.completedFuture(
                    new ChatWireSendResult(ConnectivityStatus.UNREACHABLE, SendFailureReason.ENCRYPT_FAILED));
        }
    }

    private CompletableFuture<ChatWireSendResult> encryptAndSendChatWire(
            String messageId, PeerId targetPeerId, String conversationId,
            HlcTimestamp timestamp, byte[] content, String replyToMessageId,
            String directMultiaddr, String relayMultiaddr, PreKeyBundle bundleIfNoSessionYet) {
        SignalProtocolAddress remote = new SignalProtocolAddress(targetPeerId.value(), 1);
        EncryptedFrame encryptedInit = null;
        EncryptedFrame frame;
        synchronized (cryptoLockFor(targetPeerId.value())) {
            try {
                boolean hasSession = signalStore == null || hasVerifiedSession(remote);
                if (!hasSession) {
                    if (bundleIfNoSessionYet == null) {
                        log.warn("send failed for peer {} messageId {} reason={}",
                                targetPeerId, messageId, SendFailureReason.NO_SESSION_NO_BUNDLE);
                        return CompletableFuture.completedFuture(
                                new ChatWireSendResult(ConnectivityStatus.UNREACHABLE, SendFailureReason.NO_SESSION_NO_BUNDLE));
                    }
                    establishVerifiedSession(remote, bundleIfNoSessionYet);
                    emit(listener::onNetworkStatusChanged);
                    notifySessionEstablished();
                    HandshakeInitPayload initPayload = new HandshakeInitPayload(
                            ownAddress, SUPPORTED_CAPABILITIES, signBindingFor(targetPeerId));
                    encryptedInit = encryptVerified(remote, HandshakeMessageCodec.encode(initPayload));
                }
                byte[] chatBindingSig = !peersWithVerifiedInboundReply.contains(targetPeerId.value())
                        ? signBindingFor(targetPeerId)
                        : null;
                LocalProfile localProfile = localProfileSupplier != null ? localProfileSupplier.get() : null;
                ChatMessagePayload payload = new ChatMessagePayload(
                        messageId, ownAddress, timestamp, conversationId, "text/plain",
                        content, replyToMessageId, chatBindingSig,
                        localProfile != null ? localProfile.displayName() : null,
                        localProfile != null ? localProfile.handle() : null);
                frame = encryptVerified(remote, ChatMessageCodec.encode(payload));
            } catch (Exception e) {
                SendFailureReason reason = hasCause(e, UntrustedIdentityException.class)
                        ? SendFailureReason.UNTRUSTED_IDENTITY
                        : SendFailureReason.ENCRYPT_FAILED;
                if (reason == SendFailureReason.UNTRUSTED_IDENTITY) {
                    emit(() -> listener.onPeerIdentityChanged(targetPeerId, "OUTBOUND"));
                }
                log.warn("send failed for peer {} messageId {} reason={}",
                        targetPeerId, messageId, reason, e);
                return CompletableFuture.completedFuture(
                        new ChatWireSendResult(ConnectivityStatus.UNREACHABLE, reason));
            }
        }
        if (encryptedInit != null) {
            sendEncryptedHandshakeFrame(targetPeerId.value(), directMultiaddr, relayMultiaddr, encryptedInit);
        }
        byte[] wire = EncryptedFrameCodec.encode(frame);
        long trackingId = nextRelayTrackingId();
        pendingRelaySends.put(trackingId, messageId);
        boolean mismatch = isRelayMismatch(relayMultiaddr);
        return sendOutbound(targetPeerId, directMultiaddr, relayMultiaddr, wire, "outbound chat", trackingId)
                .handle((status, error) -> {
                    if (error != null || status == null || status == ConnectivityStatus.UNREACHABLE) {
                        pendingRelaySends.remove(trackingId);
                        SendFailureReason reason = mismatch
                                ? SendFailureReason.RELAY_MISMATCH
                                : SendFailureReason.UNREACHABLE;
                        log.warn("send failed for peer {} messageId {} reason={}{}",
                                targetPeerId, messageId, reason,
                                error != null ? " (" + error + ")" : "");
                        return new ChatWireSendResult(ConnectivityStatus.UNREACHABLE, reason);
                    }
                    if (status == ConnectivityStatus.DIRECT) {
                        pendingRelaySends.remove(trackingId);
                    }
                    return new ChatWireSendResult(status, null);
                });
    }

    private long nextRelayTrackingId() {
        long trackingId = relayTrackingSeq.getAndIncrement();
        if (trackingId > 1024L) {
            pendingRelaySends.remove(trackingId - 1024L);
        }
        return trackingId;
    }

    private void safeUpdateDeliveryState(String messageId, DeliveryState newState) {
        try {
            storage.updateDeliveryState(messageId, newState);
        } catch (Exception e) {
            log.warn("failed to update delivery state for {} -> {}", messageId, newState, e);
        }
    }

    private void safeUpdateOutboxAttempt(String messageId, int attempts, long nextAttemptAt,
                                         String lastError, int sentResends) {
        try {
            storage.updateOutboxAttempt(messageId, attempts, nextAttemptAt, lastError, sentResends);
        } catch (Exception e) {
            log.warn("failed to update outbox state for {}", messageId, e);
        }
    }

    /**
     * Encrypts and sends one {@link HandshakeWireMessage} (either direction) to {@code remote} —
     * shared by both {@link #sendChatMessage}'s outbound INIT and {@link
     * #handleHandshakeMessage}'s reply RESPONSE, since both are "construct a handshake payload,
     * encrypt it under an already-established session, send it" with nothing else different.
     * Fire-and-forget: logs a failure rather than propagating one, since a capability handshake
     * failing must never be allowed to look like (or cause) a real message-send failure to a
     * caller who asked for neither.
     */
    private void sendHandshakeHello(SignalProtocolAddress remote, String targetPeerIdValue, String directMultiaddr,
                                     String relayMultiaddr, HandshakeWireMessage payload) {
        try {
            EncryptedFrame frame;
            synchronized (cryptoLockFor(targetPeerIdValue)) {
                frame = encryptVerified(remote, HandshakeMessageCodec.encode(payload));
            }
            sendEncryptedHandshakeFrame(targetPeerIdValue, directMultiaddr, relayMultiaddr, frame);
        } catch (Exception e) {
            log.warn("failed to encrypt/send handshake hello to {}", targetPeerIdValue, e);
        }
    }

    private CompletableFuture<ConnectivityStatus> sendEncryptedHandshakeFrame(
            String targetPeerIdValue, String directMultiaddr, String relayMultiaddr, EncryptedFrame frame) {
        return sendOutbound(PeerId.of(targetPeerIdValue), directMultiaddr, relayMultiaddr,
                EncryptedFrameCodec.encode(frame), "handshake")
                .whenComplete((status, error) -> {
                    if (error != null) {
                        log.warn("failed to send handshake hello to {}", targetPeerIdValue, error);
                    } else if (status == ConnectivityStatus.UNREACHABLE) {
                        log.debug("handshake hello to {} could not be delivered (peer unreachable)", targetPeerIdValue);
                    }
                });
    }

    /**
     * Offers {@code filePath} to {@code targetPeerId} — M6g-3's new public entry point for
     * initiating a file transfer, mirroring {@link #sendChatMessage}'s own shape deliberately:
     * explicit {@code directMultiaddr}/{@code relayMultiaddr} parameters, not a {@code
     * PeerRoutingTable} dependency this class doesn't otherwise have. The M6g-3 plan's original
     * sketch described {@code sendFile} as resolving addresses via {@code PeerRoutingTable}
     * directly, but building that in would have made this the only method on this class that
     * resolves its own addresses instead of receiving them — an inconsistency with an established,
     * already-proven method's own signature that a caller (the eventual M6g-4 JSON-RPC layer)
     * can trivially avoid just by calling {@code PeerRoutingTable.get(...)} itself before calling
     * this, the same way it will already need to for {@code sendChatMessage}.
     *
     * <p>Does not itself persist a {@code file_transfers} row for the sending side — the current
     * schema has no column distinguishing a sent transfer from a received one (no {@code
     * sender_peer_id}/{@code direction} field exists), so a row written here would be
     * indistinguishable from one written by {@link DefaultFileTransferHandler#onFileOffer} for an
     * inbound offer. Adding that distinction is real schema-design work this method doesn't
     * casually decide as a side effect — named here as a genuine, deliberately out-of-scope gap,
     * not a silent omission, matching this project's established practice for exactly this shape
     * of decision.
     *
     * <p><b>M6g-4 update: now returns the generated {@code transferId}.</b> Previously returned a
     * bare {@link ConnectivityStatus}, mirroring {@link #sendChatMessage}'s shape — but building
     * the {@code files.send} JSON-RPC method against it (§7: returns {@code { transferId }})
     * found that gap directly: this method already generates a {@code transferId} internally and
     * hands it to {@link #fileTransferHandler} for its own bookkeeping, but never returned it, so
     * a caller had no way to learn which transfer their own offer became. See {@link
     * FileSendResult}'s own Javadoc for the full reasoning, including why a caller-generated id
     * could not have substituted for this fix.
     *
     * @return a future that always resolves to a {@link FileSendResult}, matching {@link
     *         #sendChatMessage}'s own guarantee — never completes exceptionally.
     */
    public record MarkReadResult(int markedCount, String hlcTimestamp) {
    }

    /**
     * F-11f: offers {@code filePath} to {@code targetPeerId}. Pre-checks whether a Signal session
     * exists (establishing one from {@code bundleIfNoSessionYet} if available, or failing with
     * {@code "NO_SESSION"}), hashes the file on {@link #fileHashingExecutor} (F-12 / R-2), and
     * registers the outgoing transfer only after offer encryption succeeds so failures leak nothing.
     */
    public CompletableFuture<FileSendResult> sendFile(PeerId targetPeerId, String directMultiaddr,
                                                        String relayMultiaddr, Path filePath) {
        return sendFile(targetPeerId, directMultiaddr, relayMultiaddr, null, filePath);
    }

    public CompletableFuture<FileSendResult> sendFile(PeerId targetPeerId, String directMultiaddr,
                                                        String relayMultiaddr, PreKeyBundle bundleIfNoSessionYet,
                                                        Path filePath) {
        requireStarted();
        if (storage != null && storage.isPeerBlocked(targetPeerId)) {
            return CompletableFuture.completedFuture(
                    new FileSendResult(null, ConnectivityStatus.UNREACHABLE, SendFailureReason.PEER_BLOCKED.name()));
        }
        if (filePath == null || !Files.isRegularFile(filePath)) {
            return CompletableFuture.completedFuture(
                    new FileSendResult(null, ConnectivityStatus.UNREACHABLE, "FILE_NOT_FOUND"));
        }
        SignalProtocolAddress remote = new SignalProtocolAddress(targetPeerId.value(), 1);
        if (signalStore != null && !hasVerifiedSession(remote) && bundleIfNoSessionYet == null) {
            log.warn("sendFile rejected for peer {}: reason=NO_SESSION", targetPeerId);
            return CompletableFuture.completedFuture(
                    new FileSendResult(null, ConnectivityStatus.UNREACHABLE, "NO_SESSION"));
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                int chunkSize = FileChunker.DEFAULT_CHUNK_SIZE_BYTES;
                long fileSize = Files.size(filePath);
                int totalChunks = FileChunker.chunkCount(fileSize, chunkSize);
                String fileHash = FileChunker.sha256HexOfFile(filePath);
                FileKey fileKey = FileKey.generate();
                String transferId = UUID.randomUUID().toString();
                FileOfferPayload offer = new FileOfferPayload(
                        transferId, ownAddress, filePath.getFileName().toString(),
                        fileSize, fileHash, chunkSize, totalChunks, fileKey.bytes());
                byte[] offerBytes = FileTransferMessageCodec.encode(offer);

                EncryptedFrame encryptedInit = null;
                EncryptedFrame frame;
                synchronized (cryptoLockFor(targetPeerId.value())) {
                    if (signalStore != null && !hasVerifiedSession(remote)) {
                        if (bundleIfNoSessionYet == null) {
                            return new PreparedFileOffer(null, null, null, 0, null, null, "NO_SESSION");
                        }
                        establishVerifiedSession(remote, bundleIfNoSessionYet);
                        emit(listener::onNetworkStatusChanged);
                        notifySessionEstablished();
                        HandshakeInitPayload initPayload = new HandshakeInitPayload(
                                ownAddress, SUPPORTED_CAPABILITIES, signBindingFor(targetPeerId));
                        encryptedInit = encryptVerified(remote, HandshakeMessageCodec.encode(initPayload));
                    }
                    frame = encryptVerified(remote, offerBytes);
                }

                // Register only after encryption succeeds so crypto/session errors never leak transfer slots.
                fileTransferHandler.registerOutgoingTransfer(
                        transferId, filePath, fileKey, fileHash, chunkSize,
                        targetPeerId, directMultiaddr, relayMultiaddr);
                return new PreparedFileOffer(transferId, frame, encryptedInit, chunkSize, fileKey, fileHash, null);
            } catch (Exception e) {
                SendFailureReason reason = hasCause(e, UntrustedIdentityException.class)
                        ? SendFailureReason.UNTRUSTED_IDENTITY
                        : SendFailureReason.ENCRYPT_FAILED;
                if (reason == SendFailureReason.UNTRUSTED_IDENTITY) {
                    emit(() -> listener.onPeerIdentityChanged(targetPeerId, "OUTBOUND"));
                }
                log.warn("sendFile failed for peer {} reason={}", targetPeerId, reason, e);
                return new PreparedFileOffer(null, null, null, 0, null, null, reason.name());
            }
        }, fileHashingExecutor).thenCompose(prepared -> {
            if (prepared.errorReason() != null) {
                return CompletableFuture.completedFuture(
                        new FileSendResult(null, ConnectivityStatus.UNREACHABLE, prepared.errorReason()));
            }
            CompletableFuture<ConnectivityStatus> handshakeStage = prepared.encryptedInit() != null
                    ? sendEncryptedHandshakeFrame(
                            targetPeerId.value(), directMultiaddr, relayMultiaddr, prepared.encryptedInit())
                    : CompletableFuture.completedFuture(ConnectivityStatus.DIRECT);
            byte[] wire = EncryptedFrameCodec.encode(prepared.offerFrame());
            boolean mismatch = isRelayMismatch(relayMultiaddr);
            return handshakeStage.handle((s, err) -> null).thenCompose(ignored ->
                    sendOutbound(targetPeerId, directMultiaddr, relayMultiaddr, wire, "outbound file offer")
                            .thenApply(status -> {
                                if (status != ConnectivityStatus.UNREACHABLE) {
                                    return new FileSendResult(prepared.transferId(), status, null);
                                }
                                // The offer never left, so nothing would ever answer it.
                                fileTransferHandler.abandonOutgoingTransfer(prepared.transferId());
                                return new FileSendResult(prepared.transferId(), status,
                                        mismatch ? "RELAY_MISMATCH" : "UNREACHABLE");
                            }));
        });
    }

    private record PreparedFileOffer(
            String transferId,
            EncryptedFrame offerFrame,
            EncryptedFrame encryptedInit,
            int chunkSize,
            FileKey fileKey,
            String fileHash,
            String errorReason) {
    }

    /**
     * F-11f: cancels an active or pending file transfer locally and cleans up staging resources.
     */
    public boolean cancelFileTransfer(String transferId) {
        requireStarted();
        return fileTransferHandler.cancelFileTransfer(transferId);
    }

    /**
     * F-4 / F-11f: marks incoming messages from {@code targetPeerId} in {@code conversationId}
     * up to {@code requestedUpToHlcTimestamp} (or latest message when omitted) as {@code READ}
     * locally and transmits an encrypted {@link ReadReceiptPayload} when a session exists.
     */
    public CompletableFuture<MarkReadResult> markConversationRead(
            PeerId targetPeerId, String directMultiaddr, String relayMultiaddr,
            String conversationId, String requestedUpToHlcTimestamp) {
        requireStarted();
        String watermark = requestedUpToHlcTimestamp;
        if (watermark == null || watermark.isBlank()) {
            var latest = storage.queryMessagesBefore(conversationId, null, 1);
            if (!latest.messages().isEmpty()) {
                watermark = latest.messages().get(0).hlcTimestamp();
            }
        }
        if (watermark == null || watermark.isBlank()) {
            return CompletableFuture.completedFuture(new MarkReadResult(0, null));
        }
        HlcTimestamp parsedWatermark = HlcTimestamp.parse(watermark);
        List<String> changed = storage.markMessagesReadUpTo(conversationId, targetPeerId, watermark);
        for (String messageId : changed) {
            emit(() -> listener.onDeliveryStateChanged(messageId, DeliveryState.READ));
        }
        SignalProtocolAddress remote = new SignalProtocolAddress(targetPeerId.value(), 1);
        if (signalStore == null || hasVerifiedSession(remote)) {
            try {
                byte[] receiptWire = ChatMessageCodec.encode(
                        new ReadReceiptPayload(ConversationIds.direct(ownPeerId, targetPeerId), parsedWatermark));
                EncryptedFrame receiptFrame;
                synchronized (cryptoLockFor(targetPeerId.value())) {
                    receiptFrame = encryptVerified(remote, receiptWire);
                }
                return sendOutbound(targetPeerId, directMultiaddr, relayMultiaddr,
                        EncryptedFrameCodec.encode(receiptFrame), "read receipt")
                        .thenApply(ignored -> new MarkReadResult(changed.size(), parsedWatermark.toString()));
            } catch (Exception e) {
                log.warn("failed to encrypt/send read receipt to {}", targetPeerId, e);
            }
        }
        return CompletableFuture.completedFuture(new MarkReadResult(changed.size(), parsedWatermark.toString()));
    }

    /**
     * Accepts a previously-offered, still-pending file transfer, saving it to {@code savePath}
     * once complete. Pure delegation to {@link #fileTransferHandler} — all the real state (which
     * offers are pending, what their file key and sender address are) lives there, not here, the
     * same way {@link #handleFileTransferMessage} already delegates every inbound file-transfer
     * message without holding any transfer state itself.
     */
    public void acceptFileTransfer(String transferId, Path savePath) {
        requireStarted();
        fileTransferHandler.acceptFileTransfer(transferId, savePath);
    }

    private void handleInboundEnvelope(PeerId sender, byte[] wireData) {
        handleInboundEnvelope(sender, wireData, RelayFrame.LIVE_DELIVERY_SPOOL_ID);
    }

    private void handleInboundEnvelope(PeerId sender, byte[] wireData, long spoolId) {
        if (closing) {
            return;
        }
        inboundExecutor.submit(() -> processInboundEnvelope(sender, wireData, spoolId));
    }

    CompletableFuture<Void> submitInboundEnvelopeForTesting(PeerId sender, byte[] wireData) {
        return CompletableFuture.runAsync(
                () -> processInboundEnvelope(sender, wireData, RelayFrame.LIVE_DELIVERY_SPOOL_ID),
                inboundExecutor);
    }

    CompletableFuture<Void> submitRelayDeliveredFrameForTesting(RelayFrame frame) {
        if (frame.type() != RelayFrameType.DELIVER) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.runAsync(
                () -> processInboundEnvelope(PeerId.of(frame.peerId()), frame.payload(), frame.spoolId()),
                inboundExecutor);
    }

    private void processInboundEnvelope(PeerId sender, byte[] wireData, long spoolId) {
        processInboundEnvelope(sender, wireData, spoolId, null);
    }

    /**
     * Processes a {@code DELIVER} frame received over an open {@link ForeignRelayPool} stream,
     * routing any terminal {@code ACK(spoolId)} back to that foreign relay stream rather than the
     * home relay.
     */
    public void handleForeignRelayDeliveredFrame(RelayController foreignController, RelayFrame frame) {
        if (closing || frame == null || frame.type() != RelayFrameType.DELIVER) {
            return;
        }
        inboundExecutor.submit(() -> processInboundEnvelope(
                PeerId.of(frame.peerId()), frame.payload(), frame.spoolId(), foreignController));
    }

    private void processInboundEnvelope(
            PeerId sender, byte[] wireData, long spoolId, RelayController ackOverrideController) {
        if (closing || Thread.currentThread().isInterrupted()) {
            return;
        }
        if (storage != null && storage.isPeerBlocked(sender)) {
            log.debug("dropping inbound envelope from blocked peer {} before decryption", sender);
            ackIfSpooled(spoolId, ackOverrideController);
            return;
        }
        final DispatchedMessage dispatched;
        final ProvisionalIdentityStore provisionalStore =
                signalStore instanceof ProvisionalIdentityStore store ? store : null;
        final SignalProtocolAddress remote = new SignalProtocolAddress(sender.value(), 1);
        final boolean hadSessionBefore;
        final boolean provisionalAfterDecrypt;
        final byte[] remoteSignalIdentityKey;

        // Phase 1: framing decode, Signal decrypt, and application dispatch.
        try {
            EncryptedFrame frame = EncryptedFrameCodec.decode(wireData);

            byte[] plaintext;
            synchronized (cryptoLockFor(sender.value())) {
                hadSessionBefore = signalStore != null && signalStore.containsSession(remote);
                if (provisionalStore != null) {
                    plaintext = provisionalStore.callWithProvisionalNewIdentity(
                            () -> sessions.decrypt(remote, frame));
                    provisionalAfterDecrypt = provisionalStore.isIdentityProvisional(remote);
                    if (provisionalAfterDecrypt) {
                        // Before the lock is released: a reply sent in between would see an unverified
                        // session, discard it, and strand the rest of the sender's messages.
                        IdentityKey offered = signalStore.getIdentity(remote);
                        verifyWhileLocked(sender, remote, provisionalStore, plaintext,
                                offered != null ? offered.serialize() : null);
                    }
                } else {
                    plaintext = sessions.decrypt(remote, frame);
                    provisionalAfterDecrypt = false;
                }
                IdentityKey pinned = signalStore != null ? signalStore.getIdentity(remote) : null;
                remoteSignalIdentityKey = pinned != null ? pinned.serialize() : null;
            }

            if (frame.isPreKeyMessage()) {
                Runnable hook = preKeyConsumedHook;
                if (hook != null) {
                    try {
                        hook.run();
                    } catch (Exception hookError) {
                        log.warn("pre-key consumed hook failed", hookError);
                    }
                }
            }

            dispatched = ApplicationMessageRouter.dispatch(plaintext);
        } catch (Exception e) {
            if (hasCause(e, UntrustedIdentityException.class)) {
                emit(() -> listener.onPeerIdentityChanged(sender, "INBOUND"));
            }
            log.warn("failed to process inbound envelope from {}", sender, e);
            if (!closing && spoolId > 0 && storage != null && hasCause(e, DuplicateMessageException.class)) {
                repeatRecentDeliveryReceipts(sender);
            }
            if (!closing && sessionRepair != null && !hasSqlCause(e) && SessionRepair.isUnreadable(e)) {
                repairUnreadableSession(sender);
            }
            if (!closing && !hasSqlCause(e)) {
                // F-8c: definitively malformed/corrupt/duplicate crypto or wire bytes never recover
                // on retry, so acknowledge spooled copy terminally. Transient SQL/shutdown errors do not ACK.
                ackIfSpooled(spoolId, ackOverrideController);
            }
            return;
        }

        // Phase 2: F-5 identity verification/quarantine and durable persistence.
        try {
            if (signalStore == null) {
                handleDispatchedMessage(sender, dispatched);
                ackIfSpooled(spoolId, ackOverrideController);
                return;
            }

            expireQuarantinesOnInboundThread();

            byte[] bindingSignature = extractIdentityBindingSignature(dispatched);
            if (!provisionalAfterDecrypt) {
                if (bindingSignature != null && remoteSignalIdentityKey != null
                        && !Ed25519RecordKeys.verifyIdentityBinding(
                                sender.value(), ownPeerId.value(), remoteSignalIdentityKey, bindingSignature)) {
                    log.warn("REJECTED invalid F-5 identity-binding signature from {}", sender);
                    ackIfSpooled(spoolId, ackOverrideController);
                    return;
                }
                peersWithVerifiedInboundReply.add(sender.value());
                if (!hadSessionBefore) {
                    emit(listener::onNetworkStatusChanged);
                    notifySessionEstablished();
                }
                handleDispatchedMessage(sender, dispatched);
                ackIfSpooled(spoolId, ackOverrideController);
                return;
            }

            // F-5 / DR-4: sender identity is still provisional (inbound TOFU prior to verified Ed25519 binding).
            if (bindingSignature != null) {
                boolean valid = remoteSignalIdentityKey != null
                        && Ed25519RecordKeys.verifyIdentityBinding(
                                sender.value(), ownPeerId.value(), remoteSignalIdentityKey, bindingSignature);
                if (valid) {
                    synchronized (cryptoLockFor(sender.value())) {
                        provisionalStore.markIdentityVerified(remote);
                    }
                    peersWithVerifiedInboundReply.add(sender.value());
                    emit(listener::onNetworkStatusChanged);
                    notifySessionEstablished();
                    List<InboundIdentityQuarantine.QuarantinedEnvelope> released =
                            inboundQuarantine.release(sender.value());
                    for (InboundIdentityQuarantine.QuarantinedEnvelope queued : released) {
                        handleDispatchedMessage(sender, queued.message());
                        ackIfSpooled(queued.spoolId(), queued.ackController());
                    }
                    handleDispatchedMessage(sender, dispatched);
                } else {
                    rejectProvisionalPeer(sender, remote, provisionalStore,
                            "forged or mismatched F-5 identity-binding signature");
                }
                ackIfSpooled(spoolId, ackOverrideController);
                return;
            }

            // No binding attached to this message yet while sender is still provisional.
            if (dispatched instanceof DispatchedMessage.Handshake) {
                rejectProvisionalPeer(sender, remote, provisionalStore,
                        "missing mandatory F-5 identity-binding signature on handshake");
                ackIfSpooled(spoolId, ackOverrideController);
                return;
            }

            inboundQuarantine.enqueue(
                    sender,
                    dispatched,
                    spoolId,
                    ackOverrideController,
                    this::expireQuarantinesOnInboundThread,
                    this::ackIfSpooled);
        } catch (Exception e) {
            log.warn("failed while handling decoded message from {}", sender, e);
            if (!closing && !hasSqlCause(e) && hasCause(e, GeneralSecurityException.class)) {
                // E.g. AEADBadTagException on tampered file chunk — permanently undecryptable.
                ackIfSpooled(spoolId, ackOverrideController);
            }
            // Otherwise (e.g. transient SQL/storage error): do NOT ACK so relay preserves message.
        }
    }

    /**
     * The decrypt-independent seam: given already-decrypted plaintext, dispatch and persist.
     * Package-private deliberately — this is what {@code SessionManagerReceivePipelineTest}
     * calls directly, real execution against a real {@code StorageService}, needing neither
     * jvm-libp2p nor libsignal-client to verify the dispatch/dedup/persistence logic actually
     * works — the same testable-seam approach M6b (fake network) and M6e-1 (real SQLite, fake
     * crypto) already established.
     */
    /**
     * The message itself cannot be recovered here (its ID is inside the ciphertext), so tell the
     * user, start a fresh session and ask the sender to resend what we have not confirmed.
     */
    private void repairUnreadableSession(PeerId sender) {
        if (sessionRepair.tryAcquire("notice", sender, SessionRepair.REPAIR_COOLDOWN)) {
            emit(() -> listener.onMessageUnreadable(sender));
        }
        Function<PeerId, CompletableFuture<RepairTarget>> lookup = repairTargetLookup;
        if (lookup == null || !sessionRepair.tryAcquire("repair", sender, SessionRepair.REPAIR_COOLDOWN)) {
            return;
        }
        CompletableFuture<RepairTarget> pending;
        try {
            pending = lookup.apply(sender);
        } catch (RuntimeException e) {
            pending = CompletableFuture.failedFuture(e);
        }
        pending.whenCompleteAsync((target, error) -> {
            if (closing) {
                return;
            }
            if (target == null) {
                log.warn("could not fetch a pre-key bundle to repair the session with {}", sender, error);
                sessionRepair.release("repair", sender);
                return;
            }
            sendResendRequest(sender, target);
        }, inboundExecutor);
    }

    private void sendResendRequest(PeerId peer, RepairTarget target) {
        SignalProtocolAddress remote = new SignalProtocolAddress(peer.value(), 1);
        try {
            EncryptedFrame frame;
            synchronized (cryptoLockFor(peer.value())) {
                // A new session is started over the old one, not after deleting it: the pinned
                // identity is still enforced, and messages in flight under the old one stay readable.
                establishVerifiedSession(remote, target.bundle());
                Set<String> capabilities = new java.util.HashSet<>(SUPPORTED_CAPABILITIES);
                capabilities.add(SessionRepair.RESEND_CAPABILITY);
                frame = encryptVerified(remote, HandshakeMessageCodec.encode(
                        new HandshakeInitPayload(ownAddress, capabilities, signBindingFor(peer))));
            }
            String direct = preferredInboundDialAddress(peer, target.directMultiaddr(), "session repair");
            String relay = target.relayMultiaddr() != null ? target.relayMultiaddr() : lookupRelayMultiaddr(peer);
            sendEncryptedHandshakeFrame(peer.value(), direct, relay, frame).whenComplete((status, error) -> {
                if (error != null || status == ConnectivityStatus.UNREACHABLE) {
                    sessionRepair.release("repair", peer); // the next unreadable message tries again
                }
            });
        } catch (Exception e) {
            if (hasCause(e, UntrustedIdentityException.class)) {
                emit(() -> listener.onPeerIdentityChanged(peer, "INBOUND"));
            }
            log.warn("could not repair the session with {}", peer, e);
        }
    }

    /** The sending side: make everything unconfirmed for this peer due again. */
    private void resendUnconfirmedTo(PeerId peer) {
        if (sessionRepair == null
                || !sessionRepair.tryAcquire("resend", peer, SessionRepair.RESEND_COOLDOWN)) {
            return;
        }
        int woken = storage.wakeOutboxForResend(peer, System.currentTimeMillis());
        Runnable hook = resendRequestedHook;
        if (woken > 0 && hook != null) {
            hook.run();
        }
    }

    /**
     * A receipt for a newer message means older relay-held ones should have been confirmed too,
     * so their receipts were probably lost: send those again now.
     */
    private void recheckOlderRelayHeld(PeerId peer, String confirmedMessageId) {
        if (storage == null) {
            return;
        }
        Message confirmed = storage.getMessage(confirmedMessageId);
        if (confirmed == null || !confirmed.senderPeerId().equals(ownPeerId)
                || !confirmed.conversationId().equals(ConversationIds.direct(ownPeerId, peer))) {
            return; // not a message of ours to this peer
        }
        int woken = storage.recheckRelayHeldBefore(peer, confirmed.createdAt(), System.currentTimeMillis());
        Runnable hook = resendRequestedHook;
        if (woken > 0 && hook != null) {
            hook.run();
        }
    }

    /** Marks the identity verified if this message proves it. Phase 2 handles every other outcome. */
    private void verifyWhileLocked(PeerId sender, SignalProtocolAddress remote, ProvisionalIdentityStore store,
                                   byte[] plaintext, byte[] identityKey) {
        try {
            byte[] signature = extractIdentityBindingSignature(ApplicationMessageRouter.dispatch(plaintext));
            if (signature != null && identityKey != null && Ed25519RecordKeys.verifyIdentityBinding(
                    sender.value(), ownPeerId.value(), identityKey, signature)) {
                store.markIdentityVerified(remote);
            }
        } catch (Exception e) {
            log.debug("could not verify {} while decrypting: {}", sender, e.getMessage());
        }
    }

    void handleDecryptedPlaintext(PeerId sender, byte[] plaintext) {
        handleDispatchedMessage(sender, ApplicationMessageRouter.dispatch(plaintext));
    }

    private void handleDispatchedMessage(PeerId sender, DispatchedMessage dispatched) {
        switch (dispatched) {
            case DispatchedMessage.Chat chat -> handleChatMessage(sender, chat.message());
            case DispatchedMessage.FileTransfer file -> handleFileTransferMessage(sender, file.message());
            case DispatchedMessage.Handshake handshake -> handleHandshakeMessage(sender, handshake.message());
            case DispatchedMessage.Unknown unknown -> log.info(
                    "ignoring reserved/unrecognized application message marker {} from {} (ADR-0001 category 1)",
                    unknown.marker(), sender);
        }
    }

    /**
     * A-2 (pre-m6h-hardening-plan.md, Track A): the relay-delivered half of this class's inbound
     * pipeline — {@link #handleInboundEnvelope}'s counterpart for a message that arrived via the
     * persistent {@link RelaySession} A-1 built, rather than a direct connection. Package-private
     * so a test can call it directly with a hand-built {@link RelayFrame}, the same "prove the
     * seam in isolation" approach {@link #handleDecryptedPlaintext} already established for the
     * decrypt-independent half of this pipeline.
     *
     * <p><b>Reads {@link RelayFrame#peerId()}, never a separate sender identity.</b> This method
     * takes only the frame, deliberately — confirmed by reading {@code
     * RelayProtocol.Handler.onMessage} directly, not assumed: the {@code peerId} parameter {@code
     * RelayEventHandler.onFrame} receives is always {@code stream.remotePeerId()}, the identity of
     * whoever is on the other end of the raw stream — for this daemon's own persistent connection
     * to its relay, that's the RELAY's peer id, not whoever the relay is forwarding a message
     * from. {@code frame.peerId()} is the field {@link RelayFrame}'s own Javadoc documents as
     * carrying the true original sender for a {@code DELIVER} frame. Getting this backwards would
     * silently attribute every relayed message to the relay's own identity instead of the real
     * sender — wrong {@link SignalProtocolAddress}, a decrypt failure or worse, not a loud error.
     *
     * <p>Ignores anything that isn't a {@code DELIVER} frame: {@code FORWARD} is client-to-relay
     * only and should never arrive here, and {@code PONG} never reaches this far in the first
     * place — {@link RelaySession}'s own {@code InternalHandler} consumes it before this class's
     * downstream handler is ever called.
     */
    void handleRelayDeliveredFrame(RelayFrame frame) {
        if (frame.type() != RelayFrameType.DELIVER) {
            return;
        }
        handleInboundEnvelope(PeerId.of(frame.peerId()), frame.payload(), frame.spoolId());
    }

    /**
     * pre-m6h-hardening-plan.md finding B-2. Records the sender's declared capabilities either
     * way; additionally replies with this build's own {@link HandshakeResponsePayload} when what
     * arrived was an {@link HandshakeInitPayload} — the responding side's equivalent of {@link
     * #sendChatMessage}'s outbound "at session start" moment, except triggered by receiving the
     * peer's INIT rather than by this side initiating a send, since PQXDH's own session
     * establishment on the responding side is transparent (see this class's own Javadoc) and
     * gives no equivalent explicit hook to send from otherwise.
     */
    private void handleHandshakeMessage(PeerId sender, HandshakeWireMessage message) {
        switch (message) {
            case HandshakeInitPayload init -> {
                recordInboundFallbackRouteIfUnknown(sender, init.senderAddress());
                peerCapabilities.put(sender.value(), init.supportedCapabilities());
                log.debug("peer {} declared capabilities: {}", sender, init.supportedCapabilities());
                SignalProtocolAddress remote = new SignalProtocolAddress(sender.value(), 1);
                // F-6: prefer verified discovery route over peer-supplied init.senderAddress().
                String replyDirect = preferredInboundDialAddress(sender, init.senderAddress(), "handshake reply");
                sendHandshakeHello(remote, sender.value(), replyDirect, lookupRelayMultiaddr(sender),
                        new HandshakeResponsePayload(ownAddress, SUPPORTED_CAPABILITIES, signBindingFor(sender)));
                // Reached only after this handshake decrypted under the peer's pinned identity.
                if (init.supportedCapabilities().contains(SessionRepair.RESEND_CAPABILITY)) {
                    resendUnconfirmedTo(sender);
                }
            }
            case HandshakeResponsePayload response -> {
                recordInboundFallbackRouteIfUnknown(sender, response.senderAddress());
                peerCapabilities.put(sender.value(), response.supportedCapabilities());
                log.debug("peer {} declared capabilities: {}", sender, response.supportedCapabilities());
            }
        }
    }

    private void handleChatMessage(PeerId sender, ChatWireMessage message) {
        switch (message) {
            case ChatMessagePayload chat -> handleChatMessagePayload(sender, chat);
            // F-4: receipts are claims by the peer, not facts -- ReceiptProcessor checks them
            // against the authenticated sender and local state before anything is written, keeps
            // delivery state monotonic, and reports only real changes (including READ, which
            // previously produced no event at all).
            case DeliveryReceiptPayload receipt -> {
                receiptProcessor.onDeliveryReceipt(sender, receipt);
                recheckOlderRelayHeld(sender, receipt.messageId());
            }
            case ReadReceiptPayload read -> receiptProcessor.onReadReceipt(sender, read);
        }
    }

    private void handleChatMessagePayload(PeerId sender, ChatMessagePayload chat) {
        // Regression fix: the pre-M6 cleanup pass added this exact checkDrift-before-update gate
        // to ChatListenerMain/ChatSenderMain (see README's M5e section), on the reasoning that an
        // implausible remote timestamp should reject the message outright -- not persisted, not
        // acknowledged, clock not advanced -- rather than let it corrupt this node's own clock or
        // sit in message history with a bogus HLC order. SessionManager (M6e-2), which superseded
        // those demo Mains as the real daemon core, never picked the gate up: the block this
        // replaces called clock.update() inside a catch for RemoteTimestampRejectedException, but
        // update() can never throw that -- only checkDrift() does -- so that catch was silently
        // dead code and every remote timestamp was accepted unconditionally. Fixed by calling
        // checkDrift() first, before dedup and before persistence, matching ChatListenerMain's own
        // ordering exactly.
        try {
            clock.checkDrift(chat.hlcTimestamp());
        } catch (HybridLogicalClock.RemoteTimestampRejectedException e) {
            log.warn("REJECTED message {} from {} -- implausible timestamp ({}): {}",
                    chat.messageId(), sender, e.direction(), e.getMessage());
            return;
        }

        SignalProtocolAddress remote = new SignalProtocolAddress(sender.value(), 1);
        String conversationId = ConversationIds.direct(ownPeerId, sender);
        recordInboundFallbackRouteIfUnknown(sender, chat.senderAddress());

        // M5d dedup, consolidated here rather than duplicated per demo Main: architecture-spec
        // §15's "duplicate message delivery... -> dedup on message_id at the storage layer
        // before it ever reaches the UI." A duplicate is still acknowledged -- the sender's
        // earlier ack may have been lost -- but not re-persisted (would violate the messages
        // primary key anyway). Safe against the check-then-insert race precisely because
        // inboundExecutor is single-threaded -- see class Javadoc.
        boolean isDuplicate = storage.hasMessage(chat.messageId());

        // checkDrift() has already gated untrusted input above, so update() itself can never
        // throw RemoteTimestampRejectedException here -- safe to call unconditionally.
        clock.update(chat.hlcTimestamp());

        if (!isDuplicate) {
            // The storage-transaction-boundaries decision from the original M6 open-decisions
            // list, resolved here: the whole upsert-conversation + save-message sequence commits
            // or rolls back as one unit, not two independent writes a crash between them could
            // leave half-applied.
            Message received = storage.runInTransaction(() -> {
                storage.saveConversation(new Conversation(
                        conversationId, ConversationType.DIRECT, sender.value(), System.currentTimeMillis()));
                Message message = new Message(
                        chat.messageId(), conversationId, sender, DeviceId.DEFAULT,
                        chat.hlcTimestamp().toString(), // the ORIGINAL author's timestamp, not clock.update()'s return value
                        chat.contentType(), chat.content(), DeliveryState.DELIVERED,
                        System.currentTimeMillis(), chat.replyToMessageId());
                storage.saveMessage(message);
                return message;
            });
            seedInboundContactProfile(sender, chat.senderDisplayName(), chat.senderHandle());
            // Only for a genuine new message, never a re-acked duplicate -- see
            // DaemonEventListener.onMessageReceived's own Javadoc: "never before" persistence,
            // and never for something the caller should already know about from the first time.
            emit(() -> listener.onMessageReceived(received));
            triggerInboundHydration(sender);
        }

        // Delivery receipt, always -- for a genuine new message and for a re-acked duplicate
        // alike, matching ChatListenerMain's own established reasoning. Deliberately NOT an
        // auto-generated chat reply the way the M5c/M5d demos sent one -- that proved the round
        // trip for a one-shot demo; a real daemon has no business inventing message content on
        // a peer's behalf.
        sendDeliveryReceipt(sender, conversationId, chat.messageId(), chat.senderAddress());
    }

    private void sendDeliveryReceipt(PeerId sender, String conversationId, String messageId,
                                     String embeddedAddress) {
        SignalProtocolAddress remote = new SignalProtocolAddress(sender.value(), 1);
        try {
            byte[] receiptWire = ChatMessageCodec.encode(new DeliveryReceiptPayload(conversationId, messageId));
            EncryptedFrame receiptFrame;
            synchronized (cryptoLockFor(sender.value())) {
                receiptFrame = encryptVerified(remote, receiptWire);
            }
            // F-6: prefer verified discovery route over message-embedded senderAddress().
            String receiptAddress = preferredInboundDialAddress(sender, embeddedAddress, "delivery receipt");
            sendOutbound(sender, receiptAddress, lookupRelayMultiaddr(sender),
                    EncryptedFrameCodec.encode(receiptFrame), "delivery receipt");
        } catch (Exception e) {
            log.warn("failed to send delivery receipt to {}", sender, e);
        }
    }

    /**
     * The relay handed over a message we already have, so it went away before our acknowledgement
     * landed, and receipts sent at that time may be lost too. The copy cannot be decrypted a second
     * time, so which message it was is unknown: repeat the receipts for this peer's latest ones.
     */
    private void repeatRecentDeliveryReceipts(PeerId peer) {
        long now = System.currentTimeMillis();
        Long last = lastReceiptRepeat.get(peer);
        if (last != null && now - last < RECEIPT_REPEAT_COOLDOWN_MILLIS) {
            return; // one round already covers everything saved, and a relay cannot make us chatter
        }
        lastReceiptRepeat.put(peer, now);
        String conversationId = ConversationIds.direct(ownPeerId, peer);
        long oldest = now - OutboxWorker.DEFAULT_MAX_AGE.toMillis(); // older ones the sender gave up on
        storage.queryMessagesBefore(conversationId, null, 100).messages().stream()
                .filter(message -> message.senderPeerId().equals(peer) && message.createdAt() >= oldest)
                .sorted(java.util.Comparator.comparingLong(Message::createdAt).reversed())
                .limit(REPEATED_RECEIPTS) // receipts for an offline peer take relay spool space
                .forEach(message -> sendDeliveryReceipt(peer, conversationId, message.messageId(), null));
    }

    private void handleFileTransferMessage(PeerId sender, com.p2pchat.filetransfer.wire.FileTransferMessage message) {
        switch (message) {
            case FileOfferPayload offer -> {
                recordInboundFallbackRouteIfUnknown(sender, offer.senderAddress());
                fileTransferHandler.onFileOffer(sender, offer);
                triggerInboundHydration(sender);
            }
            case FileChunkRequestPayload request -> fileTransferHandler.onFileChunkRequest(sender, request);
            case FileChunkPayload chunk -> fileTransferHandler.onFileChunk(sender, chunk);
        }
    }

    /**
     * Seeds a {@code peer_routes} entry for an inbound-initiated peer when no verified discovery
     * route exists yet, enabling direct/relay replies and accurate {@code connectedPeers} reporting
     * without ever overwriting an existing discovery-verified route (preserving F-6).
     */
    private void seedInboundContactProfile(PeerId sender, String claimedDisplayName, String claimedHandle) {
        if (storage == null || sender == null) {
            return;
        }
        try {
            // A claimed @username is ignored: only the directory lookup can confirm one.
            Contact existing = storage.getContact(sender);
            String name = com.p2pchat.daemon.contact.ContactNames.unclaimed(storage, sender, claimedDisplayName);
            long now = System.currentTimeMillis();
            if (existing == null && claimedDisplayName != null && !claimedDisplayName.isBlank()) {
                String shown = name != null ? name : sender.value();
                storage.saveContact(new Contact(sender, shown, false, now, null));
                storage.setContactAccepted(sender, false);
                storage.upsertPeerRoute(new PeerRoute(sender, null, null, shown, null, now));
            } else if (existing != null && name != null) {
                String currentName = existing.displayName();
                if (currentName == null || currentName.isBlank()
                        || currentName.equals(sender.value()) || currentName.startsWith("@")) {
                    storage.updateContactDisplayName(sender, name);
                    storage.upsertPeerRoute(new PeerRoute(sender, null, null, name, null, now));
                }
            }
        } catch (RuntimeException e) {
            log.debug("could not seed inbound contact profile for {}: {}", sender, e.getMessage());
        }
    }

    private void triggerInboundHydration(PeerId sender) {
        Consumer<PeerId> hook = this.inboundPeerHydrationHook;
        if (hook == null || sender == null) {
            return;
        }
        try {
            hook.accept(sender);
        } catch (RuntimeException e) {
            log.debug("inbound peer hydration hook threw for {}: {}", sender, e.getMessage());
        }
    }

    private void recordInboundFallbackRouteIfUnknown(PeerId sender, String embeddedSenderAddress) {
        if (storage == null || sender == null) {
            return;
        }
        try {
            if (storage.getPeerRoute(sender) != null) {
                return;
            }
            String validDirect = dialPolicy.filterRoute(sender, embeddedSenderAddress, "inbound route seed");
            storage.upsertPeerRoute(new PeerRoute(
                    sender, validDirect, activeRelayMultiaddr(), null, null, System.currentTimeMillis()));
        } catch (RuntimeException e) {
            log.debug("could not seed inbound fallback route for {}: {}", sender, e.getMessage());
        }
    }

    private void requireStarted() {
        if (ownPeerId == null) {
            throw new IllegalStateException("SessionManager.start(...) must be called before use");
        }
    }

    /**
     * Package-private, tests only: sets the identity-dependent state {@link #start} normally
     * derives from a real network listener, without needing one. What makes {@link
     * #handleDecryptedPlaintext} genuinely testable without jvm-libp2p or libsignal-client —
     * everything it touches ({@code storage}, {@code clock}) can be real; only {@code sessions}
     * needs a fake, since the auto-delivery-receipt path calls {@code sessions.encrypt(...)}.
     *
     * <p><b>A-1 update:</b> also builds a real {@code connectionStrategy}/{@code outbound} (no
     * relay session — this is the no-relay path {@link #start(int, byte[])} itself uses), since
     * A-1 moved their construction out of the constructor and into {@code start(...)} — this
     * method exists specifically so tests never call that, but {@link
     * #handleChatMessagePayload}'s auto-delivery-receipt send genuinely needs a real, working
     * {@code outbound} to reach {@code network.sendEnvelope(...)} through, exactly as it already
     * did before A-1. Without this, every test in {@code SessionManagerReceivePipelineTest} that
     * calls {@link #handleDecryptedPlaintext} directly (bypassing {@code start()} on purpose,
     * per this class's own testable-seam design) would NPE on that send instead.
     */
    void initializeForTesting(PeerId ownPeerId, String ownAddress, HybridLogicalClock clock,
                              SecureSessionService sessions) {
        initializeForTesting(ownPeerId, ownAddress, clock, sessions, null);
    }

    void initializeForTesting(PeerId ownPeerId, String ownAddress, HybridLogicalClock clock,
                               SecureSessionService sessions, byte[] identityKeySeed) {
        this.ownPeerId = ownPeerId;
        this.ownAddress = ownAddress;
        this.identityKeySeed = identityKeySeed != null ? identityKeySeed.clone() : null;
        this.clock = clock;
        this.sessions = sessions;
        this.receiptProcessor = newReceiptProcessor();
        this.connectionStrategy = new ConnectionStrategy(network, 5_000, this::currentRelaySession);
        this.outbound = new OutboundMessageService(connectionStrategy, Duration.ofSeconds(15));
        // F-6: the many tests built on this hook use made-up loopback/10.x addresses and are about
        // something else, so they get an explicit permit-all. A test that IS about address policy
        // calls setDialPolicyForTesting. The production path (start) never reaches this method.
        setDialPolicyForTesting(DialPolicy.permitAll());
    }

    /** F-5 test hook: overrides quarantine TTL and cap. */
    void setQuarantineLimitsForTesting(Duration ttl, int maxMessagesPerPeer) {
        this.inboundQuarantine.setLimits(ttl, maxMessagesPerPeer);
    }

    /**
     * F-11e: whether the persistent relay session currently has a live connection to the relay.
     * {@code false} if no relay was configured (the 2-argument {@code start}) or the session is
     * between reconnect attempts. Read straight from {@link RelaySession#isConnected()} -- this is
     * the real state, not a guess -- so {@code network.status} no longer reports a hard-coded
     * {@code false}.
     */
    public boolean isRelayConnected() {
        RelaySession session = currentRelaySession();
        return session != null && session.isConnected();
    }

    public boolean hasRelayConfigured() {
        return relayConfigured || currentRelaySession() != null;
    }

    public String activeRelayMultiaddr() {
        RelaySession session = currentRelaySession();
        return session != null ? session.relayMultiaddr() : null;
    }

    private RelaySession currentRelaySession() {
        Supplier<RelaySession> supplier = relaySessionSupplier;
        return supplier != null ? supplier.get() : relaySession;
    }

    /** F-11e / F-8c test hook: installs a relay session without going through {@code start}. */
    void setRelaySessionForTesting(RelaySession relaySession) {
        this.relaySession = relaySession;
        this.relayConfigured = relaySession != null;
        this.relaySessionSupplier = () -> relaySession;
        if (relaySession != null) {
            relaySession.setStoredAckHandler(this::handleStoredAck);
        }
    }

    /** DR-10 hook: receives relay {@code STORED} frames confirming enqueue or live forwarding. */
    public void setStoredAckHook(Consumer<RelayFrame> storedAckHook) {
        this.storedAckHook = storedAckHook;
    }

    /** F-6 test hook: swaps the dial policy (here and in the file-transfer handler). */
    void setDialPolicyForTesting(DialPolicy dialPolicy) {
        this.dialPolicy = dialPolicy;
        fileTransferHandler.setDialPolicy(dialPolicy);
    }

    /** Resets per-peer direct backoff cleanly in fast clock-injected tests. */
    void resetDirectBackoffForTesting(PeerId peerId) {
        ConnectionStrategy strategy = connectionStrategy;
        if (strategy != null && peerId != null) {
            strategy.pathTracker().recordDirectSuccess(peerId.value());
        }
    }

    // Same logic as ChatListenerMain's own private helpers (M5c) -- not extracted to a shared
    // location and reused from there. Touching that file at all, even a safe-looking delegation
    // edit, was judged not worth risking its "untouched, proven regression tool" status for two
    // small functions -- see the README's own "Principle, not a task" note on this exact point.

    private static String extractPeerId(String multiaddr) {
        int index = multiaddr.lastIndexOf("/p2p/");
        if (index == -1) {
            throw new IllegalArgumentException("Address does not contain a /p2p/<peer-id> component: " + multiaddr);
        }
        return multiaddr.substring(index + "/p2p/".length());
    }

    private ReceiptProcessor newReceiptProcessor() {
        return new ReceiptProcessor(storage, ownPeerId,
                (messageId, state) -> emit(() -> listener.onDeliveryStateChanged(messageId, state)));
    }

    /**
     * How {@link #fileTransferHandler} actually sends a reply — the concrete implementation of
     * {@link FileTransferHandler.EncryptAndSend} passed to {@code attach(...)} in {@link #start},
     * built here because this is the one place {@code sessions} and {@code outbound} (both
     * libsignal/jvm-libp2p-typed) and the file-transfer handler's decoupled seam actually meet.
     */
    private CompletableFuture<ConnectivityStatus> encryptAndSendFileTransferMessage(
            PeerId targetPeerId, String directMultiaddr, String relayMultiaddr, FileTransferMessage message) {
        try {
            SignalProtocolAddress remote = new SignalProtocolAddress(targetPeerId.value(), 1);
            EncryptedFrame frame;
            synchronized (cryptoLockFor(targetPeerId.value())) {
                frame = encryptVerified(remote, FileTransferMessageCodec.encode(message));
            }
            return sendOutbound(targetPeerId, directMultiaddr, relayMultiaddr,
                    EncryptedFrameCodec.encode(frame), "file transfer");
        } catch (Exception e) {
            log.warn("failed to encrypt/send file transfer message {} to {}",
                    message.getClass().getSimpleName(), targetPeerId, e);
            return CompletableFuture.completedFuture(ConnectivityStatus.UNREACHABLE);
        }
    }

    private CompletableFuture<ConnectivityStatus> sendOutbound(
            PeerId targetPeerId, String directMultiaddr, String relayMultiaddr, byte[] wire, String purpose) {
        return sendOutbound(targetPeerId, directMultiaddr, relayMultiaddr, wire, purpose, 0L);
    }

    private CompletableFuture<ConnectivityStatus> sendOutbound(
            PeerId targetPeerId, String directMultiaddr, String relayMultiaddr,
            byte[] wire, String purpose, long trackingId) {
        // Every outgoing envelope passes through here, so nothing reaches a blocked peer: no retry,
        // receipt, file chunk or chunk request.
        if (storage != null && storage.isPeerBlocked(targetPeerId)) {
            log.debug("not sending {} to blocked peer {}", purpose, targetPeerId);
            return CompletableFuture.completedFuture(ConnectivityStatus.UNREACHABLE);
        }
        // -Dp2pchat.relayOnly=true skips direct connections, so that a load test on one machine
        // exercises the relay path (tools/loadtest).
        String allowedDirect = Boolean.getBoolean("p2pchat.relayOnly")
                ? null
                : dialPolicy.filterRoute(targetPeerId, directMultiaddr, purpose);
        boolean useForeignPool = isRelayMismatch(relayMultiaddr)
                || (this.foreignRelayPool != null
                        && activeRelayMultiaddr() == null
                        && relayMultiaddr != null
                        && !relayMultiaddr.isBlank());
        if (useForeignPool) {
            ForeignRelayPool pool = this.foreignRelayPool;
            if (pool == null) {
                return outbound.sendDirectOnly(allowedDirect, targetPeerId.value(), wire);
            }
            return outbound.sendDirectOnly(allowedDirect, targetPeerId.value(), wire)
                    .thenCompose(directStatus -> {
                        if (directStatus == ConnectivityStatus.DIRECT) {
                            return CompletableFuture.completedFuture(ConnectivityStatus.DIRECT);
                        }
                        return pool.forward(relayMultiaddr, targetPeerId.value(), wire, trackingId)
                                .thenApply(forwarded -> {
                                    if (Boolean.TRUE.equals(forwarded)) {
                                        ConnectionStrategy strategy = this.connectionStrategy;
                                        if (strategy != null) {
                                            strategy.pathTracker().recordRelayOnly(
                                                    targetPeerId.value(), PeerPathTracker.PathOutcome.RELAYED);
                                        }
                                        return ConnectivityStatus.RELAYED;
                                    }
                                    return ConnectivityStatus.UNREACHABLE;
                                });
                    });
        }
        return outbound.send(allowedDirect, relayMultiaddr, targetPeerId.value(), wire, trackingId);
    }

    private String preferredInboundDialAddress(PeerId sender, String embeddedAddress, String purpose) {
        Function<PeerId, PeerRoute> lookup = routeLookup;
        PeerRoute verifiedRoute = lookup != null ? lookup.apply(sender) : null;
        return dialPolicy.filterPreferred(
                sender,
                verifiedRoute != null ? verifiedRoute.directMultiaddr() : null,
                embeddedAddress,
                purpose);
    }

    private String lookupRelayMultiaddr(PeerId peer) {
        if (peer == null) {
            return null;
        }
        Function<PeerId, PeerRoute> lookup = routeLookup;
        if (lookup != null) {
            PeerRoute route = lookup.apply(peer);
            if (route != null && route.relayMultiaddr() != null && !route.relayMultiaddr().isBlank()) {
                return route.relayMultiaddr();
            }
        }
        if (storage != null) {
            PeerRoute stored = storage.getPeerRoute(peer);
            if (stored != null && stored.relayMultiaddr() != null && !stored.relayMultiaddr().isBlank()) {
                return stored.relayMultiaddr();
            }
        }
        return null;
    }

    private boolean isRelayMismatch(String contactRelayMultiaddr) {
        if (contactRelayMultiaddr == null || contactRelayMultiaddr.isBlank()) {
            return false;
        }
        String ownRelay = activeRelayMultiaddr();
        return ownRelay != null && MultiaddrPeerIds.isDistinctRelayPeer(contactRelayMultiaddr, ownRelay);
    }

    private Object cryptoLockFor(String peerIdValue) {
        return peerCryptoLocks.computeIfAbsent(peerIdValue, ignored -> new Object());
    }

    private byte[] signBindingFor(PeerId targetPeerId) {
        if (identityKeySeed == null || signalStore == null) {
            return null;
        }
        byte[] localSignalPub = signalStore.getIdentityKeyPair().getPublicKey().serialize();
        return Ed25519RecordKeys.signIdentityBinding(
                identityKeySeed, ownPeerId.value(), targetPeerId.value(), localSignalPub);
    }

    private static byte[] extractIdentityBindingSignature(DispatchedMessage msg) {
        return switch (msg) {
            case DispatchedMessage.Handshake h -> switch (h.message()) {
                case HandshakeInitPayload init -> init.identityBindingSignature();
                case HandshakeResponsePayload resp -> resp.identityBindingSignature();
            };
            case DispatchedMessage.Chat c ->
                    c.message() instanceof ChatMessagePayload chat ? chat.identityBindingSignature() : null;
            default -> null;
        };
    }

    private void ackIfSpooled(long spoolId, RelayController ackOverrideController) {
        if (spoolId <= 0 || closing) {
            return;
        }
        if (ackOverrideController != null) {
            try {
                ackOverrideController.send(RelayFrame.ack(spoolId));
            } catch (RuntimeException e) {
                log.debug("failed to send foreign relay ACK for spoolId {}: {}", spoolId, e.getMessage());
            }
            return;
        }
        RelaySession session = currentRelaySession();
        if (session != null) {
            session.sendAck(spoolId);
        }
    }

    private static boolean hasSqlCause(Throwable t) {
        return hasCause(t, SQLException.class);
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> expected) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (expected.isInstance(cur)) {
                return true;
            }
        }
        return false;
    }

    private void expireQuarantinesOnInboundThread() {
        ProvisionalIdentityStore provisionalStore =
                signalStore instanceof ProvisionalIdentityStore store ? store : null;
        inboundQuarantine.sweepExpired(
                provisionalStore,
                this::cryptoLockFor,
                peerCapabilities::remove,
                this::ackIfSpooled,
                () -> emit(listener::onNetworkStatusChanged));
    }

    private void rejectProvisionalPeer(PeerId sender, SignalProtocolAddress remote,
                                       ProvisionalIdentityStore provisionalStore, String reason) {
        inboundQuarantine.rejectPeer(
                sender,
                remote,
                provisionalStore,
                reason,
                this::cryptoLockFor,
                peerCapabilities::remove,
                this::ackIfSpooled,
                () -> emit(listener::onNetworkStatusChanged));
    }

    /**
     * Dispatches a {@link DaemonEventListener} call onto {@link #eventExecutor}, never the
     * caller's own thread — see class Javadoc for why. Fire-and-forget deliberately: a listener
     * call failing or running slowly is the listener's problem, not something that should ever
     * affect message processing's own success/failure.
     */
    private void emit(Runnable listenerCall) {
        eventExecutor.submit(() -> {
            try {
                listenerCall.run();
            } catch (Exception e) {
                log.warn("DaemonEventListener threw", e);
            }
        });
    }

    @Override
    public void close() {
        closing = true;
        quarantineScheduler.shutdownNow();
        inboundExecutor.shutdown();
        eventExecutor.shutdown();
        fileHashingExecutor.shutdownNow();
        try {
            inboundExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (fileTransferHandler instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                log.warn("error closing file transfer handler", e);
            }
        }
        if (outbound != null) {
            outbound.close();
        }
        if (relaySession != null) {
            relaySession.close();
        }
        try {
            network.stop();
        } catch (Exception e) {
            log.warn("error stopping network", e);
        }
    }
}
