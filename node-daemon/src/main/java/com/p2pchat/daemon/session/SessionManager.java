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
import com.p2pchat.model.PeerId;
import com.p2pchat.network.ConnectionStrategy;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.network.DialableAddressResolver;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.network.RelayFrameType;
import com.p2pchat.network.RelaySession;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;

import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.signal.libsignal.protocol.state.SignalProtocolStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * M6e-2: the actual heart of M6 — the long-running, multi-session core that M6a (dispatch), M6b
 * (outbound send path), and M6e-1 (persistent session store) were all built to be wired into.
 * Everything through M5e is one-shot, single-peer, hardcoded-remote demo Mains; this replaces
 * that shape with a real multi-peer daemon core, callable concurrently from any number of remote
 * peers on one listener.
 *
 * <p><b>Scope, stated explicitly — what this does and does not cover:</b>
 * <ul>
 *   <li><b>In scope:</b> the full inbound pipeline (decrypt → {@link ApplicationMessageRouter}
 *   dispatch → persist, with real dedup and storage-transaction boundaries) for chat traffic,
 *   and outbound chat sends wrapping {@link OutboundMessageService}. Both are fully buildable
 *   now — PQXDH session establishment happens transparently on the receiving side of a PreKey
 *   message (real Signal Protocol behavior: the responder derives the session from their own
 *   already-held prekey material plus what's embedded in the incoming message, no bundle needed
 *   on that side — confirmed by re-reading {@code LibsignalSecureSessionService}'s real,
 *   unmodified contract before assuming it, not taken on faith), so nothing here depends on
 *   discovery (M6f) or an RPC surface (M6g) existing yet.</li>
 *   <li><b>A-2 (pre-m6h-hardening-plan.md, Track A) is done as of this update.</b> The persistent
 *   {@link RelaySession} A-1 built now has a real {@code downstreamHandler} — see {@link
 *   #handleRelayDeliveredFrame} — wired to the exact same decrypt/dispatch pipeline {@link
 *   #handleInboundEnvelope} already gives a directly-received envelope. One correctness detail
 *   worth recording precisely, since it is exactly the kind of thing that's easy to get wrong
 *   wiring two already-proven components together: {@code RelayProtocol.Handler.onMessage}
 *   always passes the RELAY's own {@code stream.remotePeerId()} as {@code onFrame}'s sender
 *   parameter (confirmed by reading it directly, not assumed) — the true original sender for a
 *   {@code DELIVER} frame is the completely different {@link RelayFrame#peerId()} field. {@link
 *   #handleRelayDeliveredFrame}'s signature takes only the {@link RelayFrame} itself, deliberately,
 *   so a wiring mistake that reached for the wrong identity is unrepresentable at this seam, not
 *   just avoided by convention — see that method's own Javadoc.
 *   <p>The delivery-receipt reply {@link #handleChatMessagePayload} sends turned out not to need
 *   a change: it already passes {@code relayMultiaddr = null} to {@code outbound.send(...)},
 *   which looks, at a glance, like the "hardcoded null relay address" gap pre-m6h-hardening-
 *   plan.md originally named for A-2 — but tracing {@link ConnectionStrategy} precisely (not
 *   assuming) shows it resolves its relay leg from its own {@code relaySession} field once one is
 *   configured, never from that per-call parameter (see that class's own Javadoc). The reply
 *   already falls through to the persistent relay session correctly once a direct attempt to the
 *   sender's self-reported address fails or times out. Real, if minor, cost worth naming rather
 *   than leaving implicit: that direct attempt is not skipped just because a message is known to
 *   have just arrived via relay, so a reply to a relay-only peer waits out the full 5s {@code
 *   directTimeoutMillis} every time before succeeding over relay — a latency optimization left
 *   for later, not a correctness gap.</li>
 *   <li><b>M6g-3 update:</b> the file-transfer chunk state machine {@code
 *   FileReceiverMain}/{@code FileSenderMain} (M4c/M4d) proved is no longer deferred — {@link
 *   DefaultFileTransferHandler} is a real {@link FileTransferHandler} implementation, and
 *   {@link #sendFile}/{@link #acceptFileTransfer} are real methods on this class now, not a
 *   named future gap. See that class's own Javadoc for what changed versus the demos' proven
 *   logic, and why.</li>
 *   <li><b>Explicitly deferred, not silently skipped:</b> pre-key bundle lifecycle/replenishment
 *   policy. Already named as undecided when M6 was first scoped ("the persistence mechanism now
 *   exists — M6e-1 — but the generation policy is still undecided"); still true, still not this
 *   milestone's job, which is wiring the store into a daemon core, not managing its contents.</li>
 * </ul>
 *
 * <p><b>M6g-3: {@link DaemonEventListener} calls run on their own {@code eventExecutor}, never on
 * {@code inboundExecutor}.</b> {@code inboundExecutor} being single-threaded exists for one
 * narrow, load-bearing reason — see that field's own comment below — and a slow or stuck listener
 * implementation (a real one will eventually do WebSocket I/O to a possibly-slow client) has
 * nothing to do with what that thread actually protects. Decided at the same time this
 * interface's shape was designed, not discovered as a problem afterward — see {@link
 * DaemonEventListener}'s own Javadoc for the full reasoning.</p>
 *
 * <p><b>Canonical identity, applied correctly this time.</b> Every {@link SignalProtocolAddress}
 * here is built from the {@link PeerId} {@code OnEnvelopeMessage} itself delivers — confirmed,
 * by reading every construction site in {@code core-network} (M3d's own unification), that this
 * is always the real libp2p base58 peer ID, since the network layer has no dependency on
 * core-identity and could never construct anything else. Deliberately not {@code
 * identity.peerId()} (the app-identity hex ID) — the exact mismatch flagged as a real risk when
 * M6 was first scoped, and never actually made until now that a session manager exists to make
 * it in. Device id is {@code 1}, not {@code DeviceId.DEFAULT}'s {@code "0"} — checked against
 * every real {@code SignalProtocolAddress} construction site in this project (20+, zero
 * exceptions) before writing this, not assumed by analogy to the unrelated storage-layer type.
 *
 * <p><b>No per-peer {@code LibsignalSecureSessionService} map.</b> Its real methods —
 * {@code establishSession}/{@code encrypt}/{@code decrypt} — all take the remote {@code
 * SignalProtocolAddress} as a parameter rather than baking it into the object (confirmed by
 * re-reading that class before assuming otherwise), so ONE instance, constructed once this
 * node's own peer ID is known, correctly serves every remote peer — the store itself is what's
 * keyed per-address, not this service.
 *
 * <p><b>{@code signalStore} MUST already be {@code SynchronizedSignalProtocolStore}-wrapped by
 * the caller</b> — not enforced by the type system ({@link SignalProtocolStore} is the
 * parameter type, same as {@code LibsignalSecureSessionService} itself accepts), but genuinely
 * required: {@link #handleInboundEnvelope} and {@link #sendChatMessage} can run concurrently
 * (an inbound message from one peer arriving while an outbound send to another is in flight),
 * both touching the same store. This is also what correctly handles the case of two peers
 * simultaneously initiating sessions with each other — each processes the other's incoming
 * PreKey message via libsignal's own session-record handling (which already tracks a current
 * chain plus prior ones specifically for this race, deterministically converging as messages
 * decrypt against whichever state actually matches) while their own outbound establishment
 * proceeds — {@code SessionManager} adds no custom logic for this because none is needed, only
 * because it never bypasses normal establish/encrypt/decrypt calls; the store's own thread
 * safety is what keeps two concurrent callers from corrupting each other's writes to it.
 *
 * <p><b>A single-threaded inbound executor, deliberately</b> — not a small pool. Two reasons,
 * not one: the same "correctness over throughput, human-paced messaging has no realistic
 * contention problem" reasoning {@link OutboundMessageService} already established for its own
 * pool: and, concretely here, it removes a real race a pool would have — two near-simultaneous
 * deliveries of the same {@code messageId} both passing a dedup check before either's insert
 * commits, the second then failing on {@code messages}' own primary key. Strict sequential
 * processing means no two messages' check-then-insert can ever interleave, without needing to
 * verify or trust {@code StorageService}'s thread-safety under genuinely concurrent access,
 * which nothing in this project currently establishes either way.
 *
 * <p><b>A daemon does not crash on one peer's malformed input.</b> Every demo Main through M5e
 * could reasonably let an uncaught exception end the process — it was proving one thing, once.
 * This isn't: one peer sending a corrupted frame must not take down every other peer's session.
 * {@link #handleInboundEnvelope} catches broadly and logs, deliberately, where a demo would
 * have been fine letting it propagate.
 */
public final class SessionManager implements AutoCloseable {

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
    private final SignalProtocolStore signalStore;
    private final FileTransferHandler fileTransferHandler;
    private final DaemonEventListener listener;
    private final ExecutorService inboundExecutor;
    private final ExecutorService eventExecutor;
    private final ScheduledExecutorService quarantineScheduler;

    // R-1: per-peer crypto lock ordering: peerCryptoLock -> SynchronizedSignalProtocolStore -> DB.
    private final ConcurrentHashMap<String, Object> peerCryptoLocks = new ConcurrentHashMap<>();

    // DR-4: peers from whom we have verified at least one inbound message/reply; until observed,
    // every outbound ChatMessagePayload carries this node's F-5 identity-binding signature.
    private final Set<String> peersWithVerifiedInboundReply = ConcurrentHashMap.newKeySet();

    // F-5 / DR-4: memory-only per-peer quarantine queue for messages received while the sender's
    // Signal identity is still provisional (accessed exclusively on single-threaded inboundExecutor).
    private final Map<String, PeerQuarantine> inboundQuarantines = new HashMap<>();
    private volatile Duration quarantineTtl = DEFAULT_QUARANTINE_TTL;
    private volatile int maxQuarantinedMessagesPerPeer = DEFAULT_MAX_QUARANTINED_MESSAGES_PER_PEER;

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
    // F-9: notified after decrypting a PreKeyMessage so PreKeyManager can top up OPKs asynchronously.
    private volatile Runnable preKeyConsumedHook;
    // F-8c / DR-10: receives relay STORED frames (future F-8b outbox hook).
    private volatile Consumer<RelayFrame> storedAckHook;
    private volatile boolean closing = false;

    public SessionManager(PeerNetworkService network, StorageService storage, SignalProtocolStore signalStore,
                           FileTransferHandler fileTransferHandler) {
        this(network, storage, signalStore, fileTransferHandler, DaemonEventListener.NONE);
    }

    public SessionManager(PeerNetworkService network, StorageService storage, SignalProtocolStore signalStore,
                           FileTransferHandler fileTransferHandler, DaemonEventListener listener) {
        this.network = network;
        this.storage = storage;
        this.signalStore = signalStore;
        this.fileTransferHandler = fileTransferHandler;
        this.listener = listener;
        this.inboundExecutor = Executors.newSingleThreadExecutor();
        this.eventExecutor = Executors.newSingleThreadExecutor();
        this.quarantineScheduler = Executors.newSingleThreadScheduledExecutor();
    }

    public void setPreKeyConsumedHook(Runnable preKeyConsumedHook) {
        this.preKeyConsumedHook = preKeyConsumedHook;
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
        start(listenPort, identityKeySeed, null);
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
        network.start(listenPort, identityKeySeed, this::handleInboundEnvelope);

        this.identityKeySeed = identityKeySeed != null ? identityKeySeed.clone() : null;
        this.ownAddress = DialableAddressResolver.resolve(network.listenAddresses());
        String ownPeerIdValue = extractPeerId(ownAddress);
        this.ownPeerId = PeerId.of(ownPeerIdValue);
        this.clock = new HybridLogicalClock(ownPeerIdValue);
        this.receiptProcessor = newReceiptProcessor();
        this.sessions = new LibsignalSecureSessionService(signalStore, new SignalProtocolAddress(ownPeerIdValue, 1));

        if (relayMultiaddr != null && !relayMultiaddr.isBlank()) {
            // A-2: the actual sender for a DELIVER frame is frame.peerId(), never the peerId
            // parameter RelayEventHandler.onFrame receives -- see handleRelayDeliveredFrame's own
            // Javadoc for why (confirmed against RelayProtocol.Handler.onMessage directly). That
            // parameter is deliberately unused here, not forwarded, so this seam can't reintroduce
            // the mistake later.
            RelayEventHandler relayDownstreamHandler = new RelayEventHandler() {
                @Override
                public void onConnected(PeerId peerId, RelayController controller) {
                    // No-op: RelaySession's own InternalHandler already captures the controller
                    // and drives reconnect bookkeeping. This seam only needs inbound application
                    // frames -- see onFrame below.
                }

                @Override
                public void onFrame(PeerId relayPeerId, RelayFrame frame) {
                    handleRelayDeliveredFrame(frame);
                }

                @Override
                public void onDisconnected(PeerId peerId, RelayController controller) {
                    // No-op, same reasoning as onConnected.
                }
            };
            this.relaySession = new RelaySession(network, relayMultiaddr, relayDownstreamHandler,
                    () -> emit(listener::onNetworkStatusChanged));
            this.relaySession.setStoredAckHandler(frame -> {
                Consumer<RelayFrame> hook = storedAckHook;
                if (hook != null) {
                    hook.accept(frame);
                }
            });
            // A-4c: first dial happens off this thread, so a dead relay cannot hang startup.
            this.relaySession.connectAsync();
            this.connectionStrategy = new ConnectionStrategy(network, 5_000, relaySession);
        } else {
            this.connectionStrategy = new ConnectionStrategy(network, 5_000);
        }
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
            System.err.println("[session-manager] WARNING: p2pchat.allowLoopbackDials is set -- peer-supplied "
                    + "loopback addresses will be dialed. Development only.");
        }
        this.dialPolicy = DialPolicy.strict(new DialPolicy.SystemLocalSubnets(), allowLoopback);
        fileTransferHandler.setDialPolicy(dialPolicy);
    }

    public PeerId localPeerId() {
        requireStarted();
        return ownPeerId;
    }

    public boolean hasSession(PeerId peerId) {
        requireStarted();
        return signalStore.containsSession(new SignalProtocolAddress(peerId.value(), 1));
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
    public CompletableFuture<ChatSendResult> sendChatMessage(PeerId targetPeerId, String directMultiaddr,
                                                              String relayMultiaddr, PreKeyBundle bundleIfNoSessionYet,
                                                              String conversationId, String text) {
        requireStarted();
        SignalProtocolAddress remote = new SignalProtocolAddress(targetPeerId.value(), 1);
        String messageId = UUID.randomUUID().toString();
        try {
            EncryptedFrame encryptedInit = null;
            HlcTimestamp timestamp = clock.now();
            byte[] content = text.getBytes(StandardCharsets.UTF_8);
            EncryptedFrame frame;
            synchronized (cryptoLockFor(targetPeerId.value())) {
                if (bundleIfNoSessionYet != null && !signalStore.containsSession(remote)) {
                    sessions.establishSession(remote, bundleIfNoSessionYet);
                    // A session that didn't exist a moment ago now does -- see DaemonEventListener's
                    // own Javadoc for why this fires bare, with no payload, rather than trying to
                    // build the full network.status shape here.
                    emit(listener::onNetworkStatusChanged);
                    HandshakeInitPayload initPayload = new HandshakeInitPayload(
                            ownAddress, SUPPORTED_CAPABILITIES, signBindingFor(targetPeerId));
                    encryptedInit = sessions.encrypt(remote, HandshakeMessageCodec.encode(initPayload));
                }
                byte[] chatBindingSig = !peersWithVerifiedInboundReply.contains(targetPeerId.value())
                        ? signBindingFor(targetPeerId)
                        : null;
                ChatMessagePayload payload = new ChatMessagePayload(
                        messageId, ownAddress, timestamp, conversationId, "text/plain",
                        content, null, chatBindingSig);
                frame = sessions.encrypt(remote, ChatMessageCodec.encode(payload));
            }
            if (encryptedInit != null) {
                sendEncryptedHandshakeFrame(targetPeerId.value(), directMultiaddr, relayMultiaddr, encryptedInit);
            }
            byte[] wire = EncryptedFrameCodec.encode(frame);

            storage.runInTransaction(() -> {
                storage.saveConversation(new Conversation(
                        conversationId, ConversationType.DIRECT, targetPeerId.value(), System.currentTimeMillis()));
                storage.saveMessage(new Message(
                        messageId, conversationId, ownPeerId, DeviceId.DEFAULT, timestamp.toString(),
                        "text/plain", content, DeliveryState.SENDING, System.currentTimeMillis()));
                return null;
            });

            return outbound.send(directMultiaddr, relayMultiaddr, targetPeerId.value(), wire)
                    .thenApply(status -> {
                        // The delivery_state a caller sees now actually reflects whether the
                        // send worked, not just that an attempt was recorded.
                        storage.updateDeliveryState(messageId,
                                status == ConnectivityStatus.UNREACHABLE ? DeliveryState.FAILED : DeliveryState.SENT);
                        return new ChatSendResult(messageId, status);
                    });
        } catch (Exception e) {
            // Same principle as ConnectionStrategy/OutboundMessageService: a failure this early
            // (session establishment, encryption) still resolves to a definitive status rather
            // than throwing out of this method. messageId is still reported -- it was generated
            // above, before this try block -- but see ChatSendResult's own Javadoc for why this
            // specific path means it was never actually persisted, unlike the ordinary
            // UNREACHABLE case this catch block is NOT the only way to reach.
            return CompletableFuture.completedFuture(new ChatSendResult(messageId, ConnectivityStatus.UNREACHABLE));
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
                frame = sessions.encrypt(remote, HandshakeMessageCodec.encode(payload));
            }
            sendEncryptedHandshakeFrame(targetPeerIdValue, directMultiaddr, relayMultiaddr, frame);
        } catch (Exception e) {
            System.err.println("[session-manager] failed to encrypt/send handshake hello to " + targetPeerIdValue + ": " + e);
        }
    }

    private void sendEncryptedHandshakeFrame(String targetPeerIdValue, String directMultiaddr,
                                             String relayMultiaddr, EncryptedFrame frame) {
        outbound.send(directMultiaddr, relayMultiaddr, targetPeerIdValue, EncryptedFrameCodec.encode(frame))
                .whenComplete((status, error) -> {
                    if (error != null) {
                        System.err.println("[session-manager] failed to send handshake hello to " + targetPeerIdValue + ": " + error);
                    } else if (status == ConnectivityStatus.UNREACHABLE) {
                        System.out.println("[session-manager] handshake hello to " + targetPeerIdValue + " could not be delivered (peer unreachable)");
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
    public CompletableFuture<FileSendResult> sendFile(PeerId targetPeerId, String directMultiaddr,
                                                        String relayMultiaddr, Path filePath) {
        requireStarted();
        try {
            if (!Files.isRegularFile(filePath)) {
                return CompletableFuture.completedFuture(new FileSendResult(null, ConnectivityStatus.UNREACHABLE));
            }
            int chunkSize = FileChunker.DEFAULT_CHUNK_SIZE_BYTES;
            long fileSize = Files.size(filePath);
            int totalChunks = FileChunker.chunkCount(fileSize, chunkSize);
            String fileHash = FileChunker.sha256HexOfFile(filePath);
            FileKey fileKey = FileKey.generate();
            String transferId = UUID.randomUUID().toString();

            fileTransferHandler.registerOutgoingTransfer(
                    transferId, filePath, fileKey, fileHash, chunkSize, targetPeerId, directMultiaddr, relayMultiaddr);

            FileOfferPayload offer = new FileOfferPayload(transferId, ownAddress, filePath.getFileName().toString(),
                    fileSize, fileHash, chunkSize, totalChunks, fileKey.bytes());

            SignalProtocolAddress remote = new SignalProtocolAddress(targetPeerId.value(), 1);
            EncryptedFrame frame;
            synchronized (cryptoLockFor(targetPeerId.value())) {
                frame = sessions.encrypt(remote, FileTransferMessageCodec.encode(offer));
            }
            byte[] wire = EncryptedFrameCodec.encode(frame);

            return outbound.send(directMultiaddr, relayMultiaddr, targetPeerId.value(), wire)
                    .thenApply(status -> new FileSendResult(transferId, status));
        } catch (Exception e) {
            // Same principle as sendChatMessage: a failure this early still resolves to a
            // definitive status rather than throwing out of this method. transferId is null here
            // deliberately, not the local variable above (which may be unset depending on where
            // the exception was thrown from) -- a caller receiving UNREACHABLE has no use for a
            // transferId that may or may not correspond to anything FileTransferHandler actually
            // registered, so this never reports one it isn't certain about.
            return CompletableFuture.completedFuture(new FileSendResult(null, ConnectivityStatus.UNREACHABLE));
        }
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
        if (closing || Thread.currentThread().isInterrupted()) {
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
                        System.err.println("[session-manager] pre-key consumed hook failed: " + hookError);
                    }
                }
            }

            dispatched = ApplicationMessageRouter.dispatch(plaintext);
        } catch (Exception e) {
            System.err.println("[session-manager] failed to process inbound envelope from " + sender + ": " + e);
            if (!closing && !hasSqlCause(e)) {
                // F-8c: definitively malformed/corrupt/duplicate crypto or wire bytes never recover
                // on retry, so acknowledge spooled copy terminally. Transient SQL/shutdown errors do not ACK.
                ackIfSpooled(spoolId);
            }
            return;
        }

        // Phase 2: F-5 identity verification/quarantine and durable persistence.
        try {
            if (signalStore == null) {
                handleDispatchedMessage(sender, dispatched);
                ackIfSpooled(spoolId);
                return;
            }

            expireQuarantinesOnInboundThread();

            byte[] bindingSignature = extractIdentityBindingSignature(dispatched);
            if (!provisionalAfterDecrypt) {
                if (bindingSignature != null && remoteSignalIdentityKey != null
                        && !Ed25519RecordKeys.verifyIdentityBinding(
                                sender.value(), ownPeerId.value(), remoteSignalIdentityKey, bindingSignature)) {
                    System.err.println("[session-manager] REJECTED invalid F-5 identity-binding signature from " + sender);
                    ackIfSpooled(spoolId);
                    return;
                }
                peersWithVerifiedInboundReply.add(sender.value());
                if (!hadSessionBefore) {
                    emit(listener::onNetworkStatusChanged);
                }
                handleDispatchedMessage(sender, dispatched);
                ackIfSpooled(spoolId);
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
                    PeerQuarantine released = inboundQuarantines.remove(sender.value());
                    if (released != null) {
                        for (QuarantinedEnvelope queued : released.messages) {
                            handleDispatchedMessage(sender, queued.message);
                            ackIfSpooled(queued.spoolId);
                        }
                    }
                    handleDispatchedMessage(sender, dispatched);
                } else {
                    rejectProvisionalPeer(sender, remote, provisionalStore,
                            "forged or mismatched F-5 identity-binding signature");
                }
                ackIfSpooled(spoolId);
                return;
            }

            // No binding attached to this message yet while sender is still provisional.
            if (dispatched instanceof DispatchedMessage.Handshake) {
                rejectProvisionalPeer(sender, remote, provisionalStore,
                        "missing mandatory F-5 identity-binding signature on handshake");
                ackIfSpooled(spoolId);
                return;
            }

            quarantineMessageOnInboundThread(sender, dispatched, spoolId);
        } catch (Exception e) {
            System.err.println("[session-manager] failed while handling decoded message from " + sender + ": " + e);
            if (!closing && !hasSqlCause(e) && hasCause(e, GeneralSecurityException.class)) {
                // E.g. AEADBadTagException on tampered file chunk — permanently undecryptable.
                ackIfSpooled(spoolId);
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
    void handleDecryptedPlaintext(PeerId sender, byte[] plaintext) {
        handleDispatchedMessage(sender, ApplicationMessageRouter.dispatch(plaintext));
    }

    private void handleDispatchedMessage(PeerId sender, DispatchedMessage dispatched) {
        switch (dispatched) {
            case DispatchedMessage.Chat chat -> handleChatMessage(sender, chat.message());
            case DispatchedMessage.FileTransfer file -> handleFileTransferMessage(sender, file.message());
            case DispatchedMessage.Handshake handshake -> handleHandshakeMessage(sender, handshake.message());
            case DispatchedMessage.Unknown unknown -> System.out.println(
                    "[session-manager] ignoring reserved/unrecognized application message marker "
                            + unknown.marker() + " from " + sender + " (docs/adr/0001 category 1: \"ignore and log\")");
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
                peerCapabilities.put(sender.value(), init.supportedCapabilities());
                System.out.println("[session-manager] peer " + sender + " declared capabilities: " + init.supportedCapabilities());
                SignalProtocolAddress remote = new SignalProtocolAddress(sender.value(), 1);
                // F-6: init.senderAddress() is the peer's own claim about where to reach it.
                sendHandshakeHello(remote, sender.value(),
                        dialPolicy.filter(sender, init.senderAddress(), "handshake reply"), null,
                        new HandshakeResponsePayload(ownAddress, SUPPORTED_CAPABILITIES, signBindingFor(sender)));
            }
            case HandshakeResponsePayload response -> {
                peerCapabilities.put(sender.value(), response.supportedCapabilities());
                System.out.println("[session-manager] peer " + sender + " declared capabilities: " + response.supportedCapabilities());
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
            case DeliveryReceiptPayload receipt -> receiptProcessor.onDeliveryReceipt(sender, receipt);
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
            System.err.println("[session-manager] REJECTED message " + chat.messageId() + " from " + sender
                    + " -- implausible timestamp (" + e.direction() + "): " + e.getMessage());
            return;
        }

        SignalProtocolAddress remote = new SignalProtocolAddress(sender.value(), 1);
        String conversationId = ConversationIds.direct(ownPeerId, sender);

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
                        chat.contentType(), chat.content(), DeliveryState.DELIVERED, System.currentTimeMillis());
                storage.saveMessage(message);
                return message;
            });
            // Only for a genuine new message, never a re-acked duplicate -- see
            // DaemonEventListener.onMessageReceived's own Javadoc: "never before" persistence,
            // and never for something the caller should already know about from the first time.
            emit(() -> listener.onMessageReceived(received));
        }

        // Delivery receipt, always -- for a genuine new message and for a re-acked duplicate
        // alike, matching ChatListenerMain's own established reasoning. Deliberately NOT an
        // auto-generated chat reply the way the M5c/M5d demos sent one -- that proved the round
        // trip for a one-shot demo; a real daemon has no business inventing message content on
        // a peer's behalf.
        try {
            byte[] receiptWire = ChatMessageCodec.encode(new DeliveryReceiptPayload(conversationId, chat.messageId()));
            EncryptedFrame receiptFrame;
            synchronized (cryptoLockFor(sender.value())) {
                receiptFrame = sessions.encrypt(remote, receiptWire);
            }
            // F-6: chat.senderAddress() is the peer's own claim; a refused one means relay only.
            String receiptAddress = dialPolicy.filter(sender, chat.senderAddress(), "delivery receipt");
            outbound.send(receiptAddress, null, sender.value(), EncryptedFrameCodec.encode(receiptFrame));
        } catch (Exception e) {
            System.err.println("[session-manager] failed to send delivery receipt to " + sender + ": " + e);
        }
    }

    private void handleFileTransferMessage(PeerId sender, com.p2pchat.filetransfer.wire.FileTransferMessage message) {
        switch (message) {
            case FileOfferPayload offer -> fileTransferHandler.onFileOffer(sender, offer);
            case FileChunkRequestPayload request -> fileTransferHandler.onFileChunkRequest(sender, request);
            case FileChunkPayload chunk -> fileTransferHandler.onFileChunk(sender, chunk);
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
        this.connectionStrategy = new ConnectionStrategy(network, 5_000);
        this.outbound = new OutboundMessageService(connectionStrategy, Duration.ofSeconds(15));
        // F-6: the many tests built on this hook use made-up loopback/10.x addresses and are about
        // something else, so they get an explicit permit-all. A test that IS about address policy
        // calls setDialPolicyForTesting. The production path (start) never reaches this method.
        setDialPolicyForTesting(DialPolicy.permitAll());
    }

    /** F-5 test hook: overrides quarantine TTL and cap. */
    void setQuarantineLimitsForTesting(Duration ttl, int maxMessagesPerPeer) {
        this.quarantineTtl = ttl;
        this.maxQuarantinedMessagesPerPeer = maxMessagesPerPeer;
    }

    /**
     * F-11e: whether the persistent relay session currently has a live connection to the relay.
     * {@code false} if no relay was configured (the 2-argument {@code start}) or the session is
     * between reconnect attempts. Read straight from {@link RelaySession#isConnected()} -- this is
     * the real state, not a guess -- so {@code network.status} no longer reports a hard-coded
     * {@code false}.
     */
    public boolean isRelayConnected() {
        RelaySession session = relaySession;
        return session != null && session.isConnected();
    }

    /** F-11e / F-8c test hook: installs a relay session without going through {@code start}. */
    void setRelaySessionForTesting(RelaySession relaySession) {
        this.relaySession = relaySession;
        if (relaySession != null) {
            relaySession.setStoredAckHandler(frame -> {
                Consumer<RelayFrame> hook = storedAckHook;
                if (hook != null) {
                    hook.accept(frame);
                }
            });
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
                frame = sessions.encrypt(remote, FileTransferMessageCodec.encode(message));
            }
            return outbound.send(directMultiaddr, relayMultiaddr, targetPeerId.value(), EncryptedFrameCodec.encode(frame));
        } catch (Exception e) {
            return CompletableFuture.completedFuture(ConnectivityStatus.UNREACHABLE);
        }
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

    private void ackIfSpooled(long spoolId) {
        if (spoolId <= 0 || closing) {
            return;
        }
        RelaySession session = relaySession;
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

    private void quarantineMessageOnInboundThread(PeerId sender, DispatchedMessage dispatched, long spoolId) {
        long now = System.currentTimeMillis();
        String key = sender.value();
        PeerQuarantine quarantine = inboundQuarantines.get(key);
        if (quarantine == null) {
            quarantine = new PeerQuarantine(now);
            inboundQuarantines.put(key, quarantine);
            long delayMs = Math.max(1L, quarantineTtl.toMillis() + 5L);
            quarantineScheduler.schedule(() -> inboundExecutor.submit(this::expireQuarantinesOnInboundThread),
                    delayMs, TimeUnit.MILLISECONDS);
        }
        if (quarantine.messages.size() >= maxQuarantinedMessagesPerPeer) {
            System.err.println("[session-manager] quarantine capacity (" + maxQuarantinedMessagesPerPeer
                    + ") reached for provisional peer " + sender + "; dropping message");
            ackIfSpooled(spoolId);
            return;
        }
        quarantine.messages.addLast(new QuarantinedEnvelope(dispatched, spoolId));
    }

    private void expireQuarantinesOnInboundThread() {
        if (inboundQuarantines.isEmpty() || !(signalStore instanceof ProvisionalIdentityStore provisionalStore)) {
            return;
        }
        long cutoffMs = System.currentTimeMillis() - quarantineTtl.toMillis();
        var it = inboundQuarantines.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getValue().firstQueuedAtEpochMs <= cutoffMs) {
                String peerIdValue = entry.getKey();
                PeerQuarantine expired = entry.getValue();
                it.remove();
                PeerId peerId = PeerId.of(peerIdValue);
                SignalProtocolAddress remote = new SignalProtocolAddress(peerIdValue, 1);
                peerCapabilities.remove(peerIdValue);
                boolean removed;
                synchronized (cryptoLockFor(peerIdValue)) {
                    removed = provisionalStore.deleteIdentityAndSessionIfProvisional(remote);
                }
                for (QuarantinedEnvelope qe : expired.messages) {
                    ackIfSpooled(qe.spoolId);
                }
                if (removed) {
                    emit(listener::onNetworkStatusChanged);
                }
                System.err.println("[session-manager] discarded expired F-5 quarantine and provisional identity for " + peerId);
            }
        }
    }

    private void rejectProvisionalPeer(PeerId sender, SignalProtocolAddress remote,
                                       ProvisionalIdentityStore provisionalStore, String reason) {
        PeerQuarantine removedQueue = inboundQuarantines.remove(sender.value());
        peerCapabilities.remove(sender.value());
        boolean removed;
        synchronized (cryptoLockFor(sender.value())) {
            removed = provisionalStore.deleteIdentityAndSessionIfProvisional(remote);
        }
        if (removedQueue != null) {
            for (QuarantinedEnvelope qe : removedQueue.messages) {
                ackIfSpooled(qe.spoolId);
            }
        }
        if (removed) {
            emit(listener::onNetworkStatusChanged);
        }
        System.err.println("[session-manager] REJECTED provisional peer " + sender + ": " + reason);
    }

    private record QuarantinedEnvelope(DispatchedMessage message, long spoolId) {
    }

    private static final class PeerQuarantine {
        final long firstQueuedAtEpochMs;
        final Deque<QuarantinedEnvelope> messages = new ArrayDeque<>();

        PeerQuarantine(long firstQueuedAtEpochMs) {
            this.firstQueuedAtEpochMs = firstQueuedAtEpochMs;
        }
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
                System.err.println("[session-manager] DaemonEventListener threw: " + e);
            }
        });
    }

    @Override
    public void close() {
        closing = true;
        quarantineScheduler.shutdownNow();
        inboundExecutor.shutdown();
        eventExecutor.shutdown();
        try {
            inboundExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (fileTransferHandler instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                System.err.println("[session-manager] error closing file transfer handler: " + e);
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
            System.err.println("[session-manager] error stopping network: " + e);
        }
    }
}
