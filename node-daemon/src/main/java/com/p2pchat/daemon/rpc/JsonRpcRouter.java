package com.p2pchat.daemon.rpc;

import com.p2pchat.daemon.contact.ContactAddResult;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.contact.InviteCode;
import com.p2pchat.daemon.contact.InviteCodeCodec;
import com.p2pchat.daemon.crypto.SafetyNumberGenerator;
import com.p2pchat.daemon.discovery.DiscoveryPublishRejectedException;
import com.p2pchat.daemon.json.JsonArray;
import com.p2pchat.daemon.json.JsonCodec;
import com.p2pchat.daemon.json.JsonObject;
import com.p2pchat.daemon.json.JsonValue;
import com.p2pchat.daemon.relay.RelayManager;
import com.p2pchat.daemon.relay.RelayState;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.session.ChatSendResult;
import com.p2pchat.daemon.session.DaemonEventListener;
import com.p2pchat.daemon.session.FileSendResult;
import com.p2pchat.daemon.session.OutboxWorker;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.daemon.ws.WebSocketSession;
import com.p2pchat.daemon.ws.WebSocketTextHandler;
import com.p2pchat.crypto.PreKeyBundleCodec;
import com.p2pchat.discovery.DiscoveryHandles;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.messaging.wire.ChatMessagePayload;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.IdentityService;
import com.p2pchat.identity.IdentityNotFoundException;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.crypto.SignalIdentityVault;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.model.security.KeyVaultCipher;
import com.p2pchat.model.security.VaultKeyManager;
import com.p2pchat.model.security.VaultLockedException;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.PeerPathTracker;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.OutboxEntry;
import com.p2pchat.storage.model.Contact;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.FileTransfer;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.MessageHistoryPage;
import com.p2pchat.storage.model.PeerRoute;
import com.p2pchat.storage.model.TransferState;

import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * JSON-RPC 2.0 v1 request router and {@link DaemonEventListener} push-notification bridge.
 *
 * <p>Enforces daemon lifecycle gating across {@link DaemonLifecycleState#UNINITIALIZED},
 * {@link DaemonLifecycleState#LOCKED}, and {@link DaemonLifecycleState#READY}, dispatching
 * {@code identity.*}, {@code vault.*}, {@code contacts.*}, {@code conversations.*},
 * {@code messages.*}, {@code files.*}, and {@code network.*} methods and broadcasting
 * {@code event.*} notifications to authenticated WebSocket clients.
 */
public final class JsonRpcRouter implements WebSocketTextHandler, DaemonEventListener {

    private static final Logger log = LoggerFactory.getLogger(JsonRpcRouter.class);

    public static final Duration DEFAULT_BUNDLE_REFRESH_AGE = Duration.ofMinutes(10);

    /** Callback triggered once on {@code identity.create} when starting from {@link DaemonLifecycleState#UNINITIALIZED}. */
    @FunctionalInterface
    public interface IdentityInitializer {
        PeerId initializeDaemon(Identity identity) throws Exception;
    }

    /** Callback triggered once on {@code vault.unlock} when starting from {@link DaemonLifecycleState#LOCKED}. */
    @FunctionalInterface
    public interface VaultUnlocker {
        PeerId unlockDaemon(byte[] vaultMasterKey) throws Exception;
    }

    private final IdentityService identityService;
    private final Path dataDir;
    private volatile SessionManager sessionManager;
    private volatile PeerNetworkService network;
    private volatile StorageService storage;
    private volatile PeerRoutingTable routingTable;
    private volatile ContactService contactService;
    private final LongSupplier clock;
    private final Duration bundleRefreshAge;
    private final Random bundleSelectionRandom = new SecureRandom();
    private final Object lifecycleLock = new Object();
    private volatile DaemonLifecycleState lifecycleState;
    private volatile IdentityInitializer identityInitializer;
    private volatile VaultUnlocker vaultUnlocker;
    private volatile byte[] activeVaultMasterKey;
    private volatile int vaultPbkdf2Iterations = KeyVaultCipher.DEFAULT_PBKDF2_ITERATIONS;

    /**
     * The single capability this router needs from whatever transport is actually pushing bytes
     * to connected clients — see class Javadoc for why this exists instead of a direct {@code
     * DaemonWebSocketServer} dependency.
     */
    @FunctionalInterface
    public interface EventBroadcaster {
        void broadcast(String text);
    }

    private volatile EventBroadcaster eventBroadcaster;

    /**
     * Where an invite code produced by {@code identity.inviteCode} tells the recipient to look this
     * node up (the {@code d} field); {@code null} omits the field. Backed by a supplier so active
     * relay failover updates generated invites dynamically.
     */
    private volatile Supplier<String> inviteDiscoveryAddressSupplier = () -> null;
    private volatile Supplier<RelayManager.Status> relayStatusSupplier;
    private volatile LongSupplier lastDiscoveryPublishMillisSupplier = () -> 0L;
    private volatile Runnable discoveryRepublishTrigger = () -> { };
    private volatile Supplier<CompletableFuture<Void>> discoveryPublishAction;
    private volatile OutboxWorker outboxWorker;
    private volatile String configuredDefaultDisplayName;

    public JsonRpcRouter(IdentityService identityService, Path dataDir, SessionManager sessionManager,
                          PeerNetworkService network, StorageService storage, PeerRoutingTable routingTable,
                          ContactService contactService) {
        this(identityService, dataDir, sessionManager, network, storage, routingTable, contactService,
                System::currentTimeMillis, DEFAULT_BUNDLE_REFRESH_AGE);
    }

    public JsonRpcRouter(IdentityService identityService, Path dataDir, SessionManager sessionManager,
                          PeerNetworkService network, StorageService storage, PeerRoutingTable routingTable,
                          ContactService contactService, LongSupplier clock, Duration bundleRefreshAge) {
        this(identityService, dataDir, sessionManager, network, storage, routingTable, contactService,
                clock, bundleRefreshAge, DaemonLifecycleState.READY, null);
    }

    private JsonRpcRouter(IdentityService identityService, Path dataDir, SessionManager sessionManager,
                          PeerNetworkService network, StorageService storage, PeerRoutingTable routingTable,
                          ContactService contactService, LongSupplier clock, Duration bundleRefreshAge,
                          DaemonLifecycleState initialState, IdentityInitializer identityInitializer) {
        this.identityService = identityService;
        this.dataDir = dataDir;
        this.sessionManager = sessionManager;
        this.network = network;
        this.storage = storage;
        this.routingTable = routingTable;
        this.contactService = contactService;
        this.clock = clock != null ? clock : System::currentTimeMillis;
        this.bundleRefreshAge = bundleRefreshAge != null ? bundleRefreshAge : DEFAULT_BUNDLE_REFRESH_AGE;
        this.lifecycleState = initialState;
        this.identityInitializer = identityInitializer;
    }

    /** F-11a: constructs a router starting in {@link DaemonLifecycleState#UNINITIALIZED} before network bring-up. */
    public static JsonRpcRouter uninitialized(IdentityService identityService, Path dataDir,
                                              IdentityInitializer identityInitializer) {
        return new JsonRpcRouter(identityService, dataDir, null, null, null, null, null,
                System::currentTimeMillis, DEFAULT_BUNDLE_REFRESH_AGE,
                DaemonLifecycleState.UNINITIALIZED, identityInitializer);
    }

    /** Constructs a router starting in {@link DaemonLifecycleState#LOCKED} awaiting {@code vault.unlock}. */
    public static JsonRpcRouter locked(IdentityService identityService, Path dataDir,
                                       VaultUnlocker vaultUnlocker) {
        JsonRpcRouter router = new JsonRpcRouter(identityService, dataDir, null, null, null, null, null,
                System::currentTimeMillis, DEFAULT_BUNDLE_REFRESH_AGE,
                DaemonLifecycleState.LOCKED, null);
        router.vaultUnlocker = vaultUnlocker;
        return router;
    }

    /** Supplies the currently unlocked 32-byte vault master key so runtime passphrase rotation works seamlessly. */
    public void setActiveVaultMasterKey(byte[] vaultMasterKey) {
        this.activeVaultMasterKey = vaultMasterKey != null ? vaultMasterKey.clone() : null;
    }

    /** Test seam allowing faster PBKDF2 iteration counts (>= 10,000) in unit tests; production uses 600,000. */
    public void setVaultPbkdf2Iterations(int iterations) {
        if (iterations < KeyVaultCipher.MIN_PBKDF2_ITERATIONS) {
            throw new IllegalArgumentException("iterations must be >= " + KeyVaultCipher.MIN_PBKDF2_ITERATIONS);
        }
        this.vaultPbkdf2Iterations = iterations;
    }

    /** F-11a: attaches the started node services after {@code identity.create} initializes the runtime. */
    public void completeInitialization(SessionManager sessionManager, PeerNetworkService network,
                                         StorageService storage, PeerRoutingTable routingTable,
                                         ContactService contactService, OutboxWorker outboxWorker) {
        this.sessionManager = sessionManager;
        this.network = network;
        this.storage = storage;
        this.routingTable = routingTable;
        this.contactService = contactService;
        this.outboxWorker = outboxWorker;
        this.lifecycleState = DaemonLifecycleState.READY;
    }

    public DaemonLifecycleState lifecycleState() {
        return lifecycleState;
    }

    /** See class Javadoc — must be called once a real broadcaster exists, before any push event needs to go out. */
    public void setInviteDiscoveryAddress(String discoveryMultiaddr) {
        this.inviteDiscoveryAddressSupplier = () -> discoveryMultiaddr;
    }

    /** A-4b: supplies the current active relay multiaddr for generated invite codes. */
    public void setInviteDiscoveryAddressSupplier(Supplier<String> supplier) {
        this.inviteDiscoveryAddressSupplier = supplier != null ? supplier : () -> null;
    }

    /** A-4f: supplies live relay lifecycle status from {@link RelayManager}. */
    public void setRelayStatusSupplier(Supplier<RelayManager.Status> supplier) {
        this.relayStatusSupplier = supplier;
    }

    /** A-4f: supplies the last successful discovery record publication timestamp (epoch ms, 0 if none). */
    public void setLastDiscoveryPublishMillisSupplier(LongSupplier supplier) {
        this.lastDiscoveryPublishMillisSupplier = supplier != null ? supplier : () -> 0L;
    }

    /** Triggers an immediate discovery record republication when identity metadata (e.g. {@code @handle}) changes. */
    public void setDiscoveryRepublishTrigger(Runnable trigger) {
        this.discoveryRepublishTrigger = trigger != null ? trigger : () -> { };
    }

    /** Optional synchronous publish action awaited by {@code identity.setHandle} before confirming success. */
    public void setDiscoveryPublishAction(Supplier<CompletableFuture<Void>> action) {
        this.discoveryPublishAction = action;
    }

    /** Sets an optional default display name from {@code config.json} used when {@code identity.create} omits {@code displayName}. */
    public void setConfiguredDefaultDisplayName(String displayName) {
        this.configuredDefaultDisplayName = (displayName != null && !displayName.isBlank()) ? displayName : null;
    }

    /** F-8b: injects the running outbox worker used by {@code messages.retry}. */
    public void setOutboxWorker(OutboxWorker outboxWorker) {
        this.outboxWorker = outboxWorker;
    }

    private OutboxWorker resolveOutboxWorker() {
        OutboxWorker worker = this.outboxWorker;
        if (worker != null) {
            return worker;
        }
        OutboxWorker fallback = new OutboxWorker(
                storage, sessionManager, routingTable, this, contactService::refreshRoute,
                msg -> log.info("{}", msg));
        this.outboxWorker = fallback;
        return fallback;
    }

    public void attachEventBroadcaster(EventBroadcaster eventBroadcaster) {
        this.eventBroadcaster = eventBroadcaster;
    }

    // ==================================================================== WebSocketTextHandler

    @Override
    public void onMessage(WebSocketSession session, String text) {
        handle(text).thenAccept(responseText -> {
            if (responseText != null) {
                session.send(responseText);
            }
        });
    }

    /**
     * The actual request-handling logic behind {@link #onMessage}, factored out so it's testable
     * without a real {@link WebSocketSession} — that class is {@code final}, with a package-
     * private constructor directly wrapping a real Netty {@code Channel} (confirmed by reading it
     * directly, the same way {@code DaemonWebSocketServer}'s own constraint was confirmed before
     * introducing {@link EventBroadcaster} for the identical reason) — nothing could stand in for
     * one in a unit test. Package-private, not public — an internal seam for {@code
     * JsonRpcRouterTest} (same package), not part of this class's real public API.
     *
     * @return the response text to send back, or {@code null} if nothing should be sent — either
     *         a single notification, or a batch where every element was one.
     */
    CompletableFuture<String> handle(String text) {
        JsonValue parsed;
        try {
            parsed = JsonCodec.parse(text);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(null, JsonRpcError.parseError()).toJsonText());
        }

        if (parsed instanceof JsonArray batch) {
            return handleBatch(batch);
        }
        return dispatch(parsed).thenApply(response -> response == null ? null : response.toJsonText());
    }

    private CompletableFuture<String> handleBatch(JsonArray batch) {
        // JSON-RPC 2.0 §6: "If the batch rpc call itself fails to be recognized... the Response
        // from the Server MUST be a single Response object" -- an empty array is exactly that
        // case (the spec's own example response is Invalid Request), not an empty batch result.
        if (batch.elements().isEmpty()) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(null,
                    JsonRpcError.invalidRequest("batch array must not be empty")).toJsonText());
        }

        List<CompletableFuture<JsonRpcResponse>> futures = batch.elements().stream().map(this::dispatch).toList();

        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            JsonArray.Builder responses = JsonArray.builder();
            for (CompletableFuture<JsonRpcResponse> future : futures) {
                JsonRpcResponse response = future.join(); // safe: allOf above already guarantees completion
                if (response != null) {
                    responses.add(response.toJsonValue());
                }
            }
            JsonArray built = responses.build();
            // §6: "the Server should not return an empty Array... it should return nothing at
            // all" -- exactly the all-notifications case.
            return built.elements().isEmpty() ? null : JsonCodec.write(built);
        });
    }

    /**
     * Parses and dispatches one JSON-RPC request. Always resolves (never completes exceptionally,
     * matching this project's established convention), but MAY resolve to a genuine Java {@code
     * null} — exactly when the request validated as a notification (no {@code id} member) and its
     * method executed without needing to report a parse-level failure first. A parse/validation
     * failure ALWAYS resolves to a real {@link JsonRpcResponse.Error} (with {@code id: null} if
     * the id itself couldn't be determined) — a malformed request is never silently swallowed
     * just because it also happens to lack an id; only a request that's valid all the way through
     * dispatch gets to suppress its own response.
     */
    private CompletableFuture<JsonRpcResponse> dispatch(JsonValue raw) {
        JsonRpcRequest request;
        try {
            request = JsonRpcRequest.parse(raw);
        } catch (JsonRpcRequestException e) {
            return CompletableFuture.completedFuture(
                    new JsonRpcResponse.Error(e.bestEffortId(), JsonRpcError.invalidRequest(e.getMessage())));
        }
        CompletableFuture<JsonRpcResponse> result = dispatchMethod(request);
        return request.isNotification() ? result.thenApply(ignored -> null) : result;
    }

    private CompletableFuture<JsonRpcResponse> dispatchMethod(JsonRpcRequest request) {
        try {
            if (lifecycleState == DaemonLifecycleState.UNINITIALIZED) {
                return switch (request.method()) {
                    case "identity.create" -> handleIdentityCreate(request);
                    case "identity.get" -> handleIdentityGet(request);
                    case "network.status" -> handleNetworkStatus(request);
                    case "vault.status" -> handleVaultStatus(request);
                    default -> CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                            request.id(),
                            JsonRpcError.of(DaemonErrorCode.NOT_INITIALIZED,
                                    "daemon is UNINITIALIZED; call identity.create first")));
                };
            }
            if (lifecycleState == DaemonLifecycleState.LOCKED) {
                return switch (request.method()) {
                    case "vault.status" -> handleVaultStatus(request);
                    case "vault.unlock" -> handleVaultUnlock(request);
                    case "identity.get" -> handleIdentityGet(request);
                    case "network.status" -> handleNetworkStatus(request);
                    default -> CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                            request.id(),
                            JsonRpcError.of(DaemonErrorCode.VAULT_LOCKED,
                                    "daemon key vault is LOCKED; call vault.unlock first")));
                };
            }
            return switch (request.method()) {
                case "identity.create" -> handleIdentityCreate(request);
                case "identity.get" -> handleIdentityGet(request);
                case "identity.setHandle" -> handleIdentitySetHandle(request);
                case "identity.inviteCode" -> handleIdentityInviteCode(request);
                case "vault.status" -> handleVaultStatus(request);
                case "vault.unlock" -> handleVaultUnlock(request);
                case "vault.setPassphrase" -> handleVaultSetPassphrase(request);
                case "contacts.add" -> handleContactsAdd(request);
                case "contacts.resolveHandle" -> handleContactsResolveHandle(request);
                case "contacts.list" -> handleContactsList(request);
                case "contacts.accept" -> handleContactsAccept(request);
                case "contacts.rename" -> handleContactsRename(request);
                case "contacts.verify" -> handleContactsVerify(request);
                case "contacts.safetyNumber" -> handleContactsSafetyNumber(request);
                case "contacts.block" -> handleContactsBlock(request);
                case "contacts.unblock" -> handleContactsUnblock(request);
                case "contacts.blockedList" -> handleContactsBlockedList(request);
                case "contacts.resetSession" -> handleContactsResetSession(request);
                case "conversations.list" -> handleConversationsList(request);
                case "conversations.createGroup" -> deferredMethod(request,
                        "group conversations are available in a future version");
                case "messages.send" -> handleMessagesSend(request);
                case "messages.retry" -> handleMessagesRetry(request);
                case "messages.markRead" -> handleMessagesMarkRead(request);
                case "messages.history" -> handleMessagesHistory(request);
                case "files.send" -> handleFilesSend(request);
                case "files.accept" -> handleFilesAccept(request);
                case "files.cancel" -> handleFilesCancel(request);
                case "files.list" -> handleFilesList(request);
                case "network.status" -> handleNetworkStatus(request);
                case "network.connectedPeers" -> handleNetworkConnectedPeers(request);
                default -> CompletableFuture.completedFuture(
                        new JsonRpcResponse.Error(request.id(), JsonRpcError.methodNotFound(request.method())));
            };
        } catch (UnknownConversationException e) {
            return CompletableFuture.completedFuture(
                    new JsonRpcResponse.Error(request.id(),
                            JsonRpcError.of(DaemonErrorCode.UNKNOWN_CONVERSATION, e.getMessage())));
        } catch (JsonRpcParamException e) {
            return CompletableFuture.completedFuture(
                    new JsonRpcResponse.Error(request.id(), JsonRpcError.invalidParams(e.getMessage())));
        } catch (Exception e) {
            // A handler threw something genuinely unexpected -- extends SessionManager's own "a
            // daemon does not crash on one peer's malformed input" principle one layer up: this
            // daemon does not crash on one client's malformed RPC call either.
            return CompletableFuture.completedFuture(
                    new JsonRpcResponse.Error(request.id(), JsonRpcError.internalError(String.valueOf(e.getMessage()))));
        }
    }

    private static CompletableFuture<JsonRpcResponse> deferredMethod(JsonRpcRequest request, String detail) {
        return CompletableFuture.completedFuture(new JsonRpcResponse.Error(request.id(),
                JsonRpcError.of(DaemonErrorCode.METHOD_NOT_FOUND, request.method() + ": " + detail)));
    }

    // ==================================================================== method handlers

    /**
     * <b>Success path is real but practically unreachable in a normally-composed daemon</b> — see
     * class Javadoc's construction-order note. Guards against {@code
     * IdentityService.createIdentity}'s own real behavior: it unconditionally overwrites {@code
     * identity.pub}/{@code .key}/{@code .meta} with no existence check of its own (confirmed by
     * reading {@code JavaIdentityService} directly, not assumed) — calling it on a daemon that
     * already has an identity would silently destroy the keys the already-running {@code
     * SessionManager} depends on, while that running network layer kept operating under the now-
     * stale in-memory peer id. Refused outright instead, mapped to {@link
     * DaemonErrorCode#INVALID_REQUEST} for lack of a more specific named value — see that enum's
     * own Javadoc for why this is the closest fit among the ten it's limited to.
     */
    private CompletableFuture<JsonRpcResponse> handleIdentityCreate(JsonRpcRequest request)
            throws JsonRpcParamException {
        String fallbackName = configuredDefaultDisplayName != null ? configuredDefaultDisplayName : "anonymous";
        String displayName = request.optionalString("displayName", fallbackName);
        String passphrase = request.optionalString("passphrase", null);
        if (passphrase != null && !passphrase.isEmpty() && passphrase.length() < VaultKeyManager.MIN_PASSPHRASE_LENGTH) {
            throw new JsonRpcParamException(
                    "\"passphrase\" must be at least " + VaultKeyManager.MIN_PASSPHRASE_LENGTH + " characters");
        }
        Identity identity;
        PeerId canonicalPeerId;
        synchronized (lifecycleLock) {
            if (identityService.hasIdentity()) {
                return CompletableFuture.completedFuture(new JsonRpcResponse.Error(request.id(),
                        JsonRpcError.of(DaemonErrorCode.INVALID_REQUEST,
                                "an identity already exists for this daemon; identity.create refuses to overwrite it")));
            }
            try {
                identity = identityService.createIdentity(displayName);
            } catch (IllegalArgumentException e) {
                // F-13b: a rejected display name is the client's mistake, not an internal error.
                throw new JsonRpcParamException(e.getMessage());
            }
            try {
                byte[] masterKey = this.activeVaultMasterKey;
                if (masterKey == null && identityService instanceof JavaIdentityService) {
                    masterKey = VaultKeyManager.loadOrCreateUnlockedMasterKey(dataDir);
                    this.activeVaultMasterKey = masterKey.clone();
                }
                IdentityInitializer init = this.identityInitializer;
                if (init != null) {
                    canonicalPeerId = init.initializeDaemon(identity);
                } else {
                    if (masterKey != null) {
                        SignalIdentityVault.loadOrCreate(dataDir, masterKey);
                    } else {
                        SignalIdentityVault.loadOrCreate(dataDir);
                    }
                    canonicalPeerId = resolveCanonicalPeerId(identity);
                }
                if (passphrase != null && !passphrase.isEmpty()) {
                    if (masterKey == null) {
                        masterKey = VaultKeyManager.loadOrCreateUnlockedMasterKey(dataDir);
                        this.activeVaultMasterKey = masterKey.clone();
                    }
                    if (identityService instanceof JavaIdentityService jis) {
                        jis.setVaultMasterKey(masterKey);
                    }
                    VaultKeyManager.rewrapMasterKey(
                            dataDir, masterKey, passphrase.toCharArray(), vaultPbkdf2Iterations);
                }
                this.lifecycleState = DaemonLifecycleState.READY;
            } catch (Exception e) {
                this.activeVaultMasterKey = null;
                rollbackIdentityFiles();
                return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                        request.id(), JsonRpcError.internalError("failed to initialize daemon after identity creation: " + e.getMessage())));
            }
        }
        onNetworkStatusChanged();
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(), RpcJsonMapper.identityJson(identity, canonicalPeerId)));
    }

    private void rollbackIdentityFiles() {
        if (dataDir == null) {
            return;
        }
        for (String name : List.of(
                "identity.pub", "identity.key", "identity.meta",
                "signal-identity.key", "signal-identity.reg", "vault.master")) {
            try {
                Files.deleteIfExists(dataDir.resolve(name));
            } catch (Exception deleteEx) {
                log.warn("failed to remove partial identity file {} during rollback", name, deleteEx);
            }
        }
    }

    private CompletableFuture<JsonRpcResponse> handleVaultStatus(JsonRpcRequest request) {
        boolean locked = lifecycleState == DaemonLifecycleState.LOCKED;
        boolean passphraseProtected = locked || VaultKeyManager.isPassphraseProtected(dataDir);
        JsonObject status = JsonObject.builder()
                .put("state", lifecycleState.name())
                .put("locked", locked)
                .put("passphraseProtected", passphraseProtected)
                .build();
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), status));
    }

    private CompletableFuture<JsonRpcResponse> handleVaultUnlock(JsonRpcRequest request) throws JsonRpcParamException {
        String passphrase = request.requireString("passphrase");
        synchronized (lifecycleLock) {
            if (lifecycleState != DaemonLifecycleState.LOCKED) {
                JsonObject status = JsonObject.builder()
                        .put("state", lifecycleState.name())
                        .put("locked", false)
                        .put("passphraseProtected", VaultKeyManager.isPassphraseProtected(dataDir))
                        .build();
                return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), status));
            }
            byte[] masterKey;
            try {
                masterKey = VaultKeyManager.unlockWithPassphrase(dataDir, passphrase.toCharArray());
            } catch (VaultLockedException e) {
                return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                        request.id(), JsonRpcError.of(DaemonErrorCode.VAULT_LOCKED, "invalid vault passphrase")));
            }
            try {
                this.activeVaultMasterKey = masterKey.clone();
                if (identityService instanceof JavaIdentityService jis) {
                    jis.setVaultMasterKey(masterKey);
                }
                VaultUnlocker unlocker = this.vaultUnlocker;
                if (unlocker != null) {
                    unlocker.unlockDaemon(masterKey);
                }
                this.lifecycleState = DaemonLifecycleState.READY;
            } catch (Exception e) {
                return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                        request.id(), JsonRpcError.internalError("failed to start daemon after vault unlock: " + e.getMessage())));
            }
        }
        onNetworkStatusChanged();
        JsonObject result = JsonObject.builder()
                .put("state", DaemonLifecycleState.READY.name())
                .put("locked", false)
                .put("passphraseProtected", VaultKeyManager.isPassphraseProtected(dataDir))
                .build();
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), result));
    }

    private CompletableFuture<JsonRpcResponse> handleVaultSetPassphrase(JsonRpcRequest request)
            throws JsonRpcParamException {
        String currentPassphrase = request.optionalString("currentPassphrase", null);
        String newPassphrase = request.optionalString("newPassphrase", null);
        if (newPassphrase != null && !newPassphrase.isEmpty()
                && newPassphrase.length() < VaultKeyManager.MIN_PASSPHRASE_LENGTH) {
            throw new JsonRpcParamException(
                    "\"newPassphrase\" must be at least " + VaultKeyManager.MIN_PASSPHRASE_LENGTH + " characters");
        }
        synchronized (lifecycleLock) {
            byte[] masterKey;
            if (VaultKeyManager.isPassphraseProtected(dataDir)) {
                if (currentPassphrase == null || currentPassphrase.isEmpty()) {
                    throw new JsonRpcParamException(
                            "\"currentPassphrase\" is required when the vault is already passphrase-protected");
                }
                try {
                    masterKey = VaultKeyManager.unlockWithPassphrase(dataDir, currentPassphrase.toCharArray());
                } catch (VaultLockedException e) {
                    return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                            request.id(), JsonRpcError.of(DaemonErrorCode.VAULT_LOCKED, "current passphrase is incorrect")));
                }
            } else {
                masterKey = this.activeVaultMasterKey != null
                        ? this.activeVaultMasterKey.clone()
                        : VaultKeyManager.loadOrCreateUnlockedMasterKey(dataDir);
            }

            this.activeVaultMasterKey = masterKey.clone();
            if (identityService instanceof JavaIdentityService jis) {
                jis.setVaultMasterKey(masterKey);
                // Ensure any legacy plaintext identity.key is migrated under masterKey before locking
                if (jis.hasIdentity()) {
                    jis.rawPrivateKeySeed();
                }
            }
            char[] nextChars = (newPassphrase == null || newPassphrase.isEmpty())
                    ? null
                    : newPassphrase.toCharArray();
            VaultKeyManager.rewrapMasterKey(dataDir, masterKey, nextChars, vaultPbkdf2Iterations);
        }
        boolean protectedNow = VaultKeyManager.isPassphraseProtected(dataDir);
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(),
                JsonObject.builder()
                        .put("state", lifecycleState.name())
                        .put("locked", false)
                        .put("passphraseProtected", protectedNow)
                        .build()));
    }

    private CompletableFuture<JsonRpcResponse> handleIdentityGet(JsonRpcRequest request) {
        Identity identity;
        try {
            identity = identityService.loadIdentity();
        } catch (IdentityNotFoundException e) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(request.id(),
                    JsonRpcError.of(DaemonErrorCode.INVALID_REQUEST, "no identity exists for this daemon yet")));
        }
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(), RpcJsonMapper.identityJson(identity, resolveCanonicalPeerId(identity), currentFormattedHandle())));
    }

    private String currentFormattedHandle() {
        StorageService st = this.storage;
        if (st == null) {
            return null;
        }
        String raw = st.getDaemonState("identity.handle");
        String norm = DiscoveryHandles.normalizeOrNull(raw);
        return norm != null ? "@" + norm : null;
    }

    private CompletableFuture<JsonRpcResponse> handleIdentitySetHandle(JsonRpcRequest request)
            throws JsonRpcParamException {
        Identity identity;
        try {
            identity = identityService.loadIdentity();
        } catch (IdentityNotFoundException e) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(request.id(),
                    JsonRpcError.of(DaemonErrorCode.INVALID_REQUEST, "no identity exists for this daemon yet")));
        }
        String rawHandle = request.optionalString("handle", null);
        PeerId ownPeerId = resolveCanonicalPeerId(identity);
        if (rawHandle == null || rawHandle.isBlank()) {
            storage.setDaemonState("identity.handle", "");
            discoveryRepublishTrigger.run();
            return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                    request.id(), RpcJsonMapper.identityJson(identity, ownPeerId, null)));
        }

        final String normalized;
        try {
            normalized = DiscoveryHandles.normalizeHandle(rawHandle);
        } catch (IllegalArgumentException e) {
            throw new JsonRpcParamException(e.getMessage());
        }

        String activeDiscovery = inviteDiscoveryAddressSupplier.get();
        if (activeDiscovery != null && !activeDiscovery.isBlank() && contactService != null) {
            String previousHandle = storage.getDaemonState("identity.handle");
            return contactService.resolveHandle(normalized, activeDiscovery)
                    .thenCompose(resolved -> {
                        if (resolved != null && !resolved.peerId().equals(ownPeerId)) {
                            return CompletableFuture.<JsonRpcResponse>completedFuture(new JsonRpcResponse.Error(
                                    request.id(),
                                    JsonRpcError.of(DaemonErrorCode.HANDLE_TAKEN,
                                            "handle @" + normalized + " is already claimed on the active discovery server")));
                        }
                        storage.setDaemonState("identity.handle", normalized);
                        Supplier<CompletableFuture<Void>> publishAction = this.discoveryPublishAction;
                        if (publishAction == null) {
                            discoveryRepublishTrigger.run();
                            return CompletableFuture.<JsonRpcResponse>completedFuture(new JsonRpcResponse.Success(
                                    request.id(), RpcJsonMapper.identityJson(identity, ownPeerId, "@" + normalized)));
                        }
                        CompletableFuture<Void> publishFuture;
                        try {
                            CompletableFuture<Void> started = publishAction.get();
                            publishFuture = started != null
                                    ? started
                                    : CompletableFuture.failedFuture(
                                            new IllegalStateException("discovery publish returned no future"));
                        } catch (RuntimeException e) {
                            publishFuture = CompletableFuture.failedFuture(e);
                        }
                        return publishFuture.handle((ok, pubErr) -> {
                            if (pubErr == null) {
                                return (JsonRpcResponse) new JsonRpcResponse.Success(
                                        request.id(), RpcJsonMapper.identityJson(identity, ownPeerId, "@" + normalized));
                            }
                            storage.setDaemonState("identity.handle", previousHandle != null ? previousHandle : "");
                            if (previousHandle != null && !previousHandle.isBlank()) {
                                discoveryRepublishTrigger.run();
                            }
                            Throwable cause = unwrapAsyncError(pubErr);
                            DaemonErrorCode code = (cause instanceof DiscoveryPublishRejectedException rej
                                    && rej.reason() == DiscoveryPublishRejectedException.Reason.HANDLE_CONFLICT)
                                    ? DaemonErrorCode.HANDLE_TAKEN
                                    : DaemonErrorCode.RELAY_UNAVAILABLE;
                            return new JsonRpcResponse.Error(
                                    request.id(),
                                    JsonRpcError.of(code,
                                            cause.getMessage() != null
                                                    ? cause.getMessage()
                                                    : "failed to publish handle to discovery server"));
                        });
                    })
                    .exceptionally(err -> {
                        Throwable cause = unwrapAsyncError(err);
                        DaemonErrorCode code = cause instanceof ContactService.RouteVerificationException
                                ? DaemonErrorCode.MALFORMED_RECORD
                                : DaemonErrorCode.RELAY_UNAVAILABLE;
                        return new JsonRpcResponse.Error(
                                request.id(),
                                JsonRpcError.of(code,
                                        cause.getMessage() != null ? cause.getMessage() : "handle lookup failed"));
                    });
        }

        storage.setDaemonState("identity.handle", normalized);
        discoveryRepublishTrigger.run();
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(), RpcJsonMapper.identityJson(identity, ownPeerId, "@" + normalized)));
    }

    private static Throwable unwrapAsyncError(Throwable err) {
        Throwable current = err;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private PeerId resolveCanonicalPeerId(Identity identity) {
        if (identity.publicKey() != null && identity.publicKey().length >= 32) {
            try {
                byte[] raw = Ed25519RecordKeys.rawPublicKeyFromX509(identity.publicKey());
                return PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(raw));
            } catch (RuntimeException ignored) {
                // Test fakes with non-X.509 placeholder key bytes fall back below.
            }
        }
        SessionManager currentSessionManager = this.sessionManager;
        return currentSessionManager != null ? currentSessionManager.localPeerId() : PeerId.of(identity.peerId());
    }

    /**
     * {@code identity.inviteCode}: this daemon's own shareable invite code (peer id, discovery
     * address if configured, display name). Additive method (ADR-0001 category 1). Without it a
     * client had no way to learn the code another daemon needs for {@code contacts.add}.
     */
    private CompletableFuture<JsonRpcResponse> handleIdentityInviteCode(JsonRpcRequest request) {
        String displayName;
        try {
            displayName = identityService.loadIdentity().displayName();
        } catch (IdentityNotFoundException e) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(request.id(),
                    JsonRpcError.of(DaemonErrorCode.INVALID_REQUEST, "no identity exists for this daemon yet")));
        }
        String discoveryAddr = inviteDiscoveryAddressSupplier.get();
        String code = InviteCodeCodec.encode(
                new InviteCode(sessionManager.localPeerId(), discoveryAddr, displayName));
        String formattedHandle = currentFormattedHandle();
        String handleLink = null;
        if (formattedHandle != null) {
            String bare = formattedHandle.substring(1);
            handleLink = "p2pchat://u/" + bare
                    + (discoveryAddr != null && !discoveryAddr.isBlank()
                            ? "?d=" + java.net.URLEncoder.encode(discoveryAddr, java.nio.charset.StandardCharsets.UTF_8)
                            : "");
        }
        JsonObject.Builder body = JsonObject.builder()
                .put("inviteCode", code)
                .put("deepLink", "p2pchat://invite/" + code)
                .put("handle", formattedHandle == null
                        ? com.p2pchat.daemon.json.JsonNull.INSTANCE
                        : new com.p2pchat.daemon.json.JsonString(formattedHandle))
                .put("handleLink", handleLink == null
                        ? com.p2pchat.daemon.json.JsonNull.INSTANCE
                        : new com.p2pchat.daemon.json.JsonString(handleLink));
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), body.build()));
    }

    private CompletableFuture<JsonRpcResponse> handleContactsAdd(JsonRpcRequest request) throws JsonRpcParamException {
        String handle = request.optionalString("handle", null);
        String discoveryAddress = request.optionalString("discoveryAddress", null);
        boolean refresh = request.optionalBoolean("refresh", false);
        CompletableFuture<ContactAddResult> addFuture;
        if (handle != null && !handle.isBlank()) {
            addFuture = contactService.addContactByHandle(handle, discoveryAddress, refresh);
        } else {
            String inviteCode = request.requireString("inviteCode");
            addFuture = contactService.addContact(inviteCode, refresh);
        }
        return addFuture.thenApply(result -> switch (result) {
            case ContactAddResult.Added added -> {
                String conversationId = added.conversationId();
                if (conversationId == null) {
                    conversationId = ConversationIds.direct(sessionManager.localPeerId(), added.contact().peerId());
                    storage.saveConversation(new Conversation(
                            conversationId, ConversationType.DIRECT, added.contact().peerId().value(), clock.getAsLong()));
                }
                yield (JsonRpcResponse) new JsonRpcResponse.Success(
                        request.id(), RpcJsonMapper.contactJson(added.contact(), conversationId, added.warnings()));
            }
            case ContactAddResult.Failed failed ->
                    new JsonRpcResponse.Error(request.id(), JsonRpcError.of(mapContactFailureReason(failed.reason()), failed.message()));
        });
    }

    // Mapping given directly by ContactAddResult.Reason's own Javadoc, except INTERNAL_ERROR,
    // which that Javadoc explicitly leaves for "whoever composes the eventual DaemonErrorCode
    // mapping" to decide -- STORAGE_FAILURE is the closest fit: INTERNAL_ERROR fires only after a
    // successful, verified discovery lookup, at which point the realistic remaining failure is a
    // StorageService write (see ContactService.describeFailure's own comment on that call site).
    private static DaemonErrorCode mapContactFailureReason(ContactAddResult.Reason reason) {
        return switch (reason) {
            case MALFORMED_INVITE_CODE, VERIFICATION_FAILED -> DaemonErrorCode.MALFORMED_RECORD;
            case PEER_NOT_FOUND -> DaemonErrorCode.PEER_UNREACHABLE;
            case NO_DISCOVERY_SERVER, LOOKUP_FAILED -> DaemonErrorCode.RELAY_UNAVAILABLE;
            case INTERNAL_ERROR -> DaemonErrorCode.STORAGE_FAILURE;
        };
    }

    private CompletableFuture<JsonRpcResponse> handleContactsList(JsonRpcRequest request) {
        return CompletableFuture.completedFuture(
                new JsonRpcResponse.Success(request.id(),
                        RpcJsonMapper.contactsJson(storage.listContacts(), storage::isContactAccepted)));
    }

    /** The user's decision that someone who contacted them belongs in their contacts. */
    private CompletableFuture<JsonRpcResponse> handleContactsAccept(JsonRpcRequest request)
            throws JsonRpcParamException {
        PeerId peerId = parsePeerIdParam(request, "peerId");
        if (storage.getContact(peerId) == null) {
            boolean heardFrom = (routingTable != null && routingTable.get(peerId) != null)
                    || (sessionManager != null && sessionManager.hasSession(peerId));
            if (!heardFrom) {
                return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                        request.id(),
                        JsonRpcError.of(DaemonErrorCode.UNKNOWN_CONTACT, "unknown contact: " + peerId.value())));
            }
            storage.saveContact(new Contact(peerId, peerId.value(), false, clock.getAsLong(), null));
        }
        storage.setContactAccepted(peerId, true);
        return CompletableFuture.completedFuture(
                new JsonRpcResponse.Success(request.id(), RpcJsonMapper.contactJson(storage.getContact(peerId))));
    }

    private CompletableFuture<JsonRpcResponse> handleContactsRename(JsonRpcRequest request)
            throws JsonRpcParamException {
        PeerId peerId = parsePeerIdParam(request, "peerId");
        if (peerId.equals(sessionManager.localPeerId())) {
            throw new JsonRpcParamException("cannot rename this daemon's own peerId");
        }
        String displayName = request.requireString("displayName").trim();
        if (displayName.isEmpty()) {
            throw new JsonRpcParamException("\"displayName\" must not be blank");
        }
        if (displayName.codePointCount(0, displayName.length()) > JavaIdentityService.MAX_DISPLAY_NAME_LENGTH) {
            throw new JsonRpcParamException("\"displayName\" is longer than "
                    + JavaIdentityService.MAX_DISPLAY_NAME_LENGTH + " characters");
        }
        boolean bad = displayName.codePoints().anyMatch(cp -> {
            int type = Character.getType(cp);
            return type == Character.CONTROL
                    || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR;
        });
        if (bad) {
            throw new JsonRpcParamException("\"displayName\" must not contain control or line-break characters");
        }

        if (storage.getContact(peerId) != null) {
            storage.updateContactDisplayName(peerId, displayName);
        } else if ((routingTable != null && routingTable.get(peerId) != null)
                || (sessionManager != null && sessionManager.hasSession(peerId))) {
            storage.saveContact(new Contact(peerId, displayName, false, clock.getAsLong(), null));
        } else {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                    request.id(),
                    JsonRpcError.of(DaemonErrorCode.UNKNOWN_CONTACT, "unknown contact: " + peerId.value())));
        }
        storage.setContactAccepted(peerId, true); // naming someone is accepting them
        if (routingTable != null && routingTable.get(peerId) != null) {
            routingTable.upsert(new PeerRoute(peerId, null, null, displayName, null, clock.getAsLong()));
        }
        return CompletableFuture.completedFuture(
                new JsonRpcResponse.Success(request.id(), RpcJsonMapper.contactJson(storage.getContact(peerId))));
    }

    private CompletableFuture<JsonRpcResponse> handleContactsResolveHandle(JsonRpcRequest request)
            throws JsonRpcParamException {
        String handle = request.requireString("handle");
        String discoveryAddress = request.optionalString("discoveryAddress", null);
        final String normalized;
        try {
            normalized = DiscoveryHandles.normalizeHandle(handle);
        } catch (IllegalArgumentException e) {
            throw new JsonRpcParamException(e.getMessage());
        }
        return contactService.resolveHandle(normalized, discoveryAddress)
                .thenApply(resolved -> {
                    if (resolved == null) {
                        return (JsonRpcResponse) new JsonRpcResponse.Success(
                                request.id(),
                                JsonObject.builder()
                                        .put("found", false)
                                        .put("handle", "@" + normalized)
                                        .build());
                    }
                    return new JsonRpcResponse.Success(
                            request.id(),
                            JsonObject.builder()
                                    .put("found", true)
                                    .put("handle", "@" + resolved.handle())
                                    .put("peerId", resolved.peerId().value())
                                    .put("displayName", resolved.displayName() == null
                                            ? com.p2pchat.daemon.json.JsonNull.INSTANCE
                                            : new com.p2pchat.daemon.json.JsonString(resolved.displayName()))
                                    .put("relayMultiaddr", resolved.relayMultiaddr() == null
                                            ? com.p2pchat.daemon.json.JsonNull.INSTANCE
                                            : new com.p2pchat.daemon.json.JsonString(resolved.relayMultiaddr()))
                                    .build());
                })
                .exceptionally(err -> {
                    Throwable cause = err instanceof CompletionException && err.getCause() != null
                            ? err.getCause() : err;
                    DaemonErrorCode code = cause instanceof ContactService.RouteVerificationException
                            ? DaemonErrorCode.MALFORMED_RECORD
                            : DaemonErrorCode.RELAY_UNAVAILABLE;
                    return new JsonRpcResponse.Error(
                            request.id(),
                            JsonRpcError.of(code, cause.getMessage() != null ? cause.getMessage() : "handle lookup failed"));
                });
    }

    private CompletableFuture<JsonRpcResponse> handleContactsVerify(JsonRpcRequest request) throws JsonRpcParamException {
        PeerId peerId = parsePeerIdParam(request, "peerId");
        boolean verified = request.optionalBoolean("verified", true);
        if (!storage.setContactVerified(peerId, verified)) {
            if (storage.getContact(peerId) == null) {
                PeerRoute route = routingTable != null ? routingTable.get(peerId) : null;
                boolean knownInbound = route != null || (sessionManager != null && sessionManager.hasSession(peerId));
                if (knownInbound) {
                    String name = (route != null && route.displayName() != null && !route.displayName().isBlank())
                            ? route.displayName()
                            : peerId.value();
                    storage.saveContact(new Contact(peerId, name, verified, clock.getAsLong()));
                    return CompletableFuture.completedFuture(
                            new JsonRpcResponse.Success(request.id(), RpcJsonMapper.contactJson(storage.getContact(peerId))));
                }
            }
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                    request.id(),
                    JsonRpcError.of(DaemonErrorCode.UNKNOWN_CONTACT, "unknown contact: " + peerId.value())));
        }
        if (verified) {
            storage.setContactAccepted(peerId, true);
        }
        Contact updated = storage.getContact(peerId);
        return CompletableFuture.completedFuture(
                new JsonRpcResponse.Success(request.id(), RpcJsonMapper.contactJson(updated)));
    }

    private CompletableFuture<JsonRpcResponse> handleContactsBlock(JsonRpcRequest request) throws JsonRpcParamException {
        PeerId peerId = parsePeerIdParam(request, "peerId");
        if (peerId.equals(sessionManager.localPeerId())) {
            throw new JsonRpcParamException("cannot block this daemon's own peerId");
        }
        String reason = request.optionalString("reason", null);
        long blockedAt = clock.getAsLong();
        storage.blockPeer(peerId, reason, blockedAt);
        // Cancel any active transfers in the direct conversation with this blocked peer
        String directConversationId = ConversationIds.direct(sessionManager.localPeerId(), peerId);
        for (FileTransfer transfer : storage.listFileTransfers(directConversationId)) {
            // Everything unfinished, so that no transfer can resume and no saved key remains.
            if (transfer.state() != TransferState.COMPLETED
                    && transfer.state() != TransferState.CANCELLED) {
                sessionManager.cancelFileTransfer(transfer.transferId());
            }
        }
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(),
                JsonObject.builder()
                        .put("peerId", peerId.value())
                        .put("blocked", true)
                        .put("blockedAt", blockedAt)
                        .build()));
    }

    private CompletableFuture<JsonRpcResponse> handleContactsUnblock(JsonRpcRequest request) throws JsonRpcParamException {
        PeerId peerId = parsePeerIdParam(request, "peerId");
        boolean removed = storage.unblockPeer(peerId);
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(),
                JsonObject.builder()
                        .put("peerId", peerId.value())
                        .put("unblocked", removed)
                        .build()));
    }

    private CompletableFuture<JsonRpcResponse> handleContactsBlockedList(JsonRpcRequest request) {
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(), RpcJsonMapper.blockedPeersJson(storage.listBlockedPeers())));
    }

    private CompletableFuture<JsonRpcResponse> handleContactsResetSession(JsonRpcRequest request)
            throws JsonRpcParamException {
        PeerId peerId = parsePeerIdParam(request, "peerId");
        if (peerId.equals(sessionManager.localPeerId())) {
            throw new JsonRpcParamException("cannot reset session with this daemon's own peerId");
        }
        boolean sessionReset = sessionManager.resetPeerSession(peerId);
        return contactService.refreshRoute(peerId)
                .handle((refreshed, err) -> refreshed != null && err == null)
                .thenApply(routeRefreshed -> {
                    int rescheduled = storage.rescheduleAllOutboxForPeer(peerId, clock.getAsLong());
                    if (rescheduled > 0) {
                        OutboxWorker worker = this.outboxWorker;
                        if (worker != null) {
                            worker.triggerNow();
                        }
                    }
                    return (JsonRpcResponse) new JsonRpcResponse.Success(
                            request.id(),
                            JsonObject.builder()
                                    .put("peerId", peerId.value())
                                    .put("sessionReset", sessionReset)
                                    .put("routeRefreshed", routeRefreshed)
                                    .put("rescheduledOutboxCount", rescheduled)
                                    .build());
                });
    }

    private CompletableFuture<JsonRpcResponse> handleContactsSafetyNumber(JsonRpcRequest request)
            throws JsonRpcParamException {
        PeerId remotePeerId = parsePeerIdParam(request, "peerId");
        Contact contact = storage.getContact(remotePeerId);
        PeerRoute route = routingTable.get(remotePeerId);
        if (contact == null && route == null && !sessionManager.hasSession(remotePeerId)) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                    request.id(),
                    JsonRpcError.of(DaemonErrorCode.UNKNOWN_CONTACT, "unknown contact: " + remotePeerId.value())));
        }
        PeerId localPeerId = sessionManager.localPeerId();
        byte[] localSignalKey = sessionManager.localSignalIdentityKeyBytes();
        byte[] remoteSignalKey = sessionManager.remoteSignalIdentityKeyBytes(remotePeerId);
        if (remoteSignalKey == null && route != null && route.hasPreKeyBundle()) {
            PreKeyBundle cachedBundle = decodeBundleIfPresent(route);
            if (cachedBundle != null && cachedBundle.getIdentityKey() != null) {
                remoteSignalKey = cachedBundle.getIdentityKey().serialize();
            }
        }
        SafetyNumberGenerator.SafetyNumber safety = SafetyNumberGenerator.generate(
                localPeerId, localSignalKey, remotePeerId, remoteSignalKey);
        JsonArray.Builder groups = JsonArray.builder();
        for (String chunk : safety.groups()) {
            groups.add(new com.p2pchat.daemon.json.JsonString(chunk));
        }

        JsonObject payload = JsonObject.builder()
                .put("peerId", remotePeerId.value())
                .put("verified", contact != null && contact.verified())
                .put("signalIdentityBound", safety.signalIdentityBound())
                .put("safetyNumber", safety.formatted())
                .put("groups", groups.build())
                .build();
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), payload));
    }

    private static PeerId parsePeerIdParam(JsonRpcRequest request, String field) throws JsonRpcParamException {
        String raw = request.requireString(field);
        try {
            return PeerId.of(raw);
        } catch (IllegalArgumentException e) {
            throw new JsonRpcParamException("\"" + field + "\" must be a non-blank peer ID");
        }
    }

    private CompletableFuture<JsonRpcResponse> handleConversationsList(JsonRpcRequest request) {
        return CompletableFuture.completedFuture(
                new JsonRpcResponse.Success(request.id(), RpcJsonMapper.conversationsJson(storage.listConversations())));
    }

    private CompletableFuture<JsonRpcResponse> handleMessagesSend(JsonRpcRequest request)
            throws JsonRpcParamException, UnknownConversationException {
        String conversationId = request.requireString("conversationId");
        String contentType = request.optionalString("contentType", "text/plain");
        String content = request.requireString("content");
        String replyToMessageId = request.optionalString("replyToMessageId", null);
        if (replyToMessageId != null) {
            if (replyToMessageId.isBlank()) {
                replyToMessageId = null;
            } else {
                try {
                    java.util.UUID.fromString(replyToMessageId);
                } catch (IllegalArgumentException e) {
                    throw new JsonRpcParamException("\"replyToMessageId\" must be a valid UUID");
                }
            }
        }

        if (!contentType.equals("text/plain")) {
            // See class Javadoc's "contentType is currently rejected" note.
            throw new JsonRpcParamException(
                    "\"contentType\" must currently be \"text/plain\" -- SessionManager does not yet support other content types");
        }
        if (content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > ChatMessagePayload.MAX_CONTENT_BYTES) {
            throw new JsonRpcParamException(
                    "\"content\" exceeds maximum size of " + ChatMessagePayload.MAX_CONTENT_BYTES + " bytes");
        }

        PeerId targetPeerId = resolveOtherPartyOfDirectConversation(conversationId);
        if (storage.isPeerBlocked(targetPeerId)) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                    request.id(),
                    JsonRpcError.of(DaemonErrorCode.PEER_BLOCKED,
                            "cannot send message to blocked peer: " + targetPeerId.value())));
        }
        final String effectiveReplyTo = replyToMessageId;
        return withRefreshedRouteIfNeeded(request.id(), targetPeerId, false,
                route -> sendWithResolvedRoute(request.id(), targetPeerId, route, conversationId, content, effectiveReplyTo));
    }

    private CompletableFuture<JsonRpcResponse> handleMessagesRetry(JsonRpcRequest request)
            throws JsonRpcParamException, UnknownConversationException {
        String messageId = request.requireString("messageId");
        Message message = storage.getMessage(messageId);
        if (message == null) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                    request.id(), JsonRpcError.of(DaemonErrorCode.INVALID_REQUEST, "unknown messageId: " + messageId)));
        }
        if (!message.senderPeerId().equals(sessionManager.localPeerId())) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                    request.id(), JsonRpcError.of(DaemonErrorCode.INVALID_REQUEST, "cannot retry an inbound message")));
        }
        if (message.state() == DeliveryState.DELIVERED || message.state() == DeliveryState.READ) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                    request.id(), JsonRpcError.of(DaemonErrorCode.INVALID_REQUEST,
                    "message is already " + message.state().name())));
        }
        PeerId targetPeerId = resolveOtherPartyOfDirectConversation(message.conversationId());
        return withRefreshedRouteIfNeeded(request.id(), targetPeerId, true, route ->
                resolveOutboxWorker().retryMessageNow(messageId, targetPeerId, route).thenApply(result -> {
                    DeliveryState updatedState = result.status() == ConnectivityStatus.UNREACHABLE
                            ? DeliveryState.FAILED
                            : DeliveryState.SENT;
                    JsonObject.Builder body = JsonObject.builder()
                            .put("messageId", result.messageId())
                            .put("state", updatedState.name());
                    if (result.failureReason() != null) {
                        body.put("failureReason", result.failureReason());
                    }
                    return (JsonRpcResponse) new JsonRpcResponse.Success(request.id(), body.build());
                }));
    }

    private CompletableFuture<JsonRpcResponse> withRefreshedRouteIfNeeded(
            JsonValue requestId, PeerId targetPeerId, boolean refreshWhenMissingBundle,
            Function<PeerRoute, CompletableFuture<JsonRpcResponse>> action) {
        PeerRoute initialRoute = routingTable.get(targetPeerId);
        boolean needsRefresh = initialRoute != null
                && !sessionManager.hasSession(targetPeerId)
                && ((refreshWhenMissingBundle && !initialRoute.hasPreKeyBundle())
                        || (initialRoute.hasPreKeyBundle() && isBundleStale(initialRoute)));
        if (needsRefresh) {
            return contactService.refreshRoute(targetPeerId)
                    .handle((refreshed, error) -> {
                        if (error != null) {
                            Throwable cause = error instanceof CompletionException && error.getCause() != null
                                    ? error.getCause() : error;
                            if (cause instanceof ContactService.RouteVerificationException verificationError) {
                                return new RefreshOutcome(null, verificationError);
                            }
                            log.warn("discovery refresh for stale bundle of {} failed, falling back to cached bundle: {}",
                                    targetPeerId, cause.getMessage());
                            return new RefreshOutcome(initialRoute, null);
                        }
                        return new RefreshOutcome(refreshed != null ? refreshed : initialRoute, null);
                    })
                    .thenCompose(outcome -> {
                        if (outcome.verificationError() != null) {
                            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                                    requestId,
                                    JsonRpcError.of(DaemonErrorCode.MALFORMED_RECORD,
                                            outcome.verificationError().getMessage())));
                        }
                        return action.apply(outcome.route());
                    });
        }
        return action.apply(initialRoute);
    }

    private record RefreshOutcome(PeerRoute route, ContactService.RouteVerificationException verificationError) {
    }

    private boolean isBundleStale(PeerRoute route) {
        if (route.bundleFetchedAt() <= 0) {
            return true;
        }
        return (clock.getAsLong() - route.bundleFetchedAt()) > bundleRefreshAge.toMillis();
    }

    private CompletableFuture<JsonRpcResponse> sendWithResolvedRoute(
            JsonValue requestId, PeerId targetPeerId, PeerRoute route,
            String conversationId, String content, String replyToMessageId) {
        String directMultiaddr = route == null ? null : route.directMultiaddr();
        String relayMultiaddr = route == null ? null : route.relayMultiaddr();
        PreKeyBundle bundle = decodeBundleIfPresent(route);

        return sessionManager.sendChatMessage(
                        targetPeerId, directMultiaddr, relayMultiaddr, bundle, conversationId, content, replyToMessageId)
                .thenApply(result -> {
                    if ("PEER_BLOCKED".equals(result.failureReason())) {
                        return (JsonRpcResponse) new JsonRpcResponse.Error(
                                requestId,
                                JsonRpcError.of(DaemonErrorCode.PEER_BLOCKED,
                                        "cannot send message to blocked peer: " + targetPeerId.value()));
                    }
                    DeliveryState state = result.status() == ConnectivityStatus.UNREACHABLE
                            ? DeliveryState.FAILED
                            : DeliveryState.SENT;
                    JsonObject.Builder body = JsonObject.builder()
                            .put("messageId", result.messageId())
                            .put("state", state.name());
                    if (result.failureReason() != null) {
                        body.put("failureReason", result.failureReason());
                    }
                    return (JsonRpcResponse) new JsonRpcResponse.Success(requestId, body.build());
                });
    }

    private CompletableFuture<JsonRpcResponse> handleMessagesMarkRead(JsonRpcRequest request)
            throws JsonRpcParamException, UnknownConversationException {
        String conversationId = request.requireString("conversationId");
        PeerId targetPeerId = resolveOtherPartyOfDirectConversation(conversationId);
        String upTo = request.optionalString("upToHlcTimestamp",
                request.optionalString("readUpToHlcTimestamp", null));
        PeerRoute route = routingTable.get(targetPeerId);
        String directMultiaddr = route == null ? null : route.directMultiaddr();
        String relayMultiaddr = route == null ? null : route.relayMultiaddr();
        try {
            return sessionManager.markConversationRead(
                            targetPeerId, directMultiaddr, relayMultiaddr, conversationId, upTo)
                    .thenApply(result -> (JsonRpcResponse) new JsonRpcResponse.Success(
                            request.id(),
                            JsonObject.builder()
                                    .put("markedCount", result.markedCount())
                                    .put("hlcTimestamp", result.hlcTimestamp())
                                    .build()));
        } catch (IllegalArgumentException e) {
            throw new JsonRpcParamException("invalid HLC timestamp: " + e.getMessage());
        }
    }

    private CompletableFuture<JsonRpcResponse> handleMessagesHistory(JsonRpcRequest request)
            throws JsonRpcParamException, UnknownConversationException {
        String conversationId = request.requireString("conversationId");
        if (storage.getConversation(conversationId) == null && ensureConversationForKnownContact(conversationId) == null) {
            throw new UnknownConversationException(conversationId);
        }
        String before = request.optionalString("before", null);
        int limit = request.optionalInt("limit", 50);
        if (limit <= 0) {
            throw new JsonRpcParamException("\"limit\" must be positive");
        }
        MessageHistoryPage page = storage.queryMessagesBefore(conversationId, before, limit);
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(), RpcJsonMapper.messagesHistoryJson(page.messages(), page.nextBefore(), this::storedFailureReason)));
    }

    /**
     * Why a FAILED message failed. The outbox row holds the last error until it is removed, and a
     * FAILED message loses its row only when it expires.
     */
    private String storedFailureReason(Message message) {
        if (message.state() != DeliveryState.FAILED) {
            return null;
        }
        OutboxEntry entry = storage.getOutboxEntry(message.messageId());
        return entry == null ? "EXPIRED" : entry.lastError();
    }

    private CompletableFuture<JsonRpcResponse> handleFilesSend(JsonRpcRequest request)
            throws JsonRpcParamException, UnknownConversationException {
        String conversationId = request.requireString("conversationId");
        String filePath = request.requireString("filePath");

        PeerId targetPeerId = resolveOtherPartyOfDirectConversation(conversationId);
        if (storage.isPeerBlocked(targetPeerId)) {
            return CompletableFuture.completedFuture(new JsonRpcResponse.Error(
                    request.id(),
                    JsonRpcError.of(DaemonErrorCode.PEER_BLOCKED,
                            "cannot send file to blocked peer: " + targetPeerId.value())));
        }
        return withRefreshedRouteIfNeeded(request.id(), targetPeerId, true, route -> {
            String directMultiaddr = route == null ? null : route.directMultiaddr();
            String relayMultiaddr = route == null ? null : route.relayMultiaddr();
            PreKeyBundle bundle = decodeBundleIfPresent(route);

            return sessionManager.sendFile(targetPeerId, directMultiaddr, relayMultiaddr, bundle, Path.of(filePath))
                    .thenApply(result -> {
                        if (result.transferId() == null) {
                            DaemonErrorCode errorCode;
                            String detail;
                            if ("PEER_BLOCKED".equals(result.failureReason())) {
                                errorCode = DaemonErrorCode.PEER_BLOCKED;
                                detail = "cannot send file to blocked peer: " + targetPeerId.value();
                            } else if ("NO_SESSION".equals(result.failureReason())) {
                                errorCode = DaemonErrorCode.NO_SESSION;
                                detail = "NO_SESSION: no Signal session or pre-key bundle for peer " + targetPeerId;
                            } else if ("UNTRUSTED_IDENTITY".equals(result.failureReason())
                                    || "ENCRYPT_FAILED".equals(result.failureReason())) {
                                errorCode = DaemonErrorCode.CRYPTO_FAILURE;
                                detail = "file offer encryption failed: " + result.failureReason();
                            } else {
                                errorCode = DaemonErrorCode.PEER_UNREACHABLE;
                                detail = "file offer could not be sent (file not found, or the offer failed before registration)";
                            }
                            return (JsonRpcResponse) new JsonRpcResponse.Error(
                                    request.id(), JsonRpcError.of(errorCode, detail));
                        }
                        JsonObject.Builder body = JsonObject.builder().put("transferId", result.transferId());
                        if (result.failureReason() != null) {
                            body.put("failureReason", result.failureReason());
                        }
                        return (JsonRpcResponse) new JsonRpcResponse.Success(request.id(), body.build());
                    });
        });
    }

    private CompletableFuture<JsonRpcResponse> handleFilesCancel(JsonRpcRequest request) throws JsonRpcParamException {
        String transferId = request.requireString("transferId");
        boolean cancelled = sessionManager.cancelFileTransfer(transferId);
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(
                request.id(), JsonObject.builder().put("cancelled", cancelled).build()));
    }

    private CompletableFuture<JsonRpcResponse> handleFilesList(JsonRpcRequest request)
            throws JsonRpcParamException, UnknownConversationException {
        String conversationId = request.optionalString("conversationId", null);
        if (conversationId != null && !conversationId.isBlank()) {
            if (storage.getConversation(conversationId) == null
                    && ensureConversationForKnownContact(conversationId) == null) {
                throw new UnknownConversationException(conversationId);
            }
        } else {
            conversationId = null;
        }
        List<FileTransfer> transfers = storage.listFileTransfers(conversationId);
        JsonArray.Builder array = JsonArray.builder();
        for (FileTransfer transfer : transfers) {
            int chunksReceived = "OUTGOING".equalsIgnoreCase(transfer.direction())
                    ? (transfer.state() == TransferState.COMPLETED ? transfer.totalChunks() : 0)
                    : storage.countReceivedChunks(transfer.transferId());
            array.add(RpcJsonMapper.fileTransferJson(transfer, chunksReceived));
        }
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), array.build()));
    }

    private CompletableFuture<JsonRpcResponse> handleFilesAccept(JsonRpcRequest request) throws JsonRpcParamException {
        String transferId = request.requireString("transferId");
        String savePath = request.requireString("savePath");
        // Pure delegation, matching SessionManager.acceptFileTransfer's own shape -- no
        // pre-validation of transferId here (e.g. "does this offer exist/is it still pending")
        // beyond what DefaultFileTransferHandler already does internally (its own already-tested
        // "duplicate accept protection" and quiet-ignore-on-unknown-id behavior -- see README's
        // M6g-3 section), trusted rather than re-implemented here.
        sessionManager.acceptFileTransfer(transferId, Path.of(savePath));
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), RpcJsonMapper.emptyResult()));
    }

    private CompletableFuture<JsonRpcResponse> handleNetworkStatus(JsonRpcRequest request) {
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), currentLifecycleNetworkStatusJson()));
    }

    private JsonObject currentLifecycleNetworkStatusJson() {
        if (lifecycleState == DaemonLifecycleState.UNINITIALIZED) {
            return RpcJsonMapper.uninitializedNetworkStatusJson();
        }
        if (lifecycleState == DaemonLifecycleState.LOCKED) {
            PeerId peerId = null;
            String displayName = null;
            try {
                Identity publicIdentity = identityService.loadIdentity();
                displayName = publicIdentity.displayName();
                peerId = resolveCanonicalPeerId(publicIdentity);
            } catch (Exception ignored) {
                // Public metadata optional while locked
            }
            return RpcJsonMapper.lockedNetworkStatusJson(peerId, displayName);
        }
        return buildNetworkStatusJson();
    }

    private CompletableFuture<JsonRpcResponse> handleNetworkConnectedPeers(JsonRpcRequest request) {
        JsonArray.Builder peers = JsonArray.builder();
        boolean relayConnected = sessionManager.isRelayConnected();
        for (PeerRoute route : routingTable.list()) {
            if (!sessionManager.hasSession(route.peerId())) {
                continue;
            }
            PeerPathTracker.PathOutcome outcome = sessionManager.pathOutcomeFor(route.peerId());
            String pathStatus = outcome != null
                    ? outcome.name()
                    : (relayConnected ? "RELAYED" : "UNKNOWN");
            boolean connected = outcome == PeerPathTracker.PathOutcome.DIRECT
                    || (outcome == PeerPathTracker.PathOutcome.RELAYED && relayConnected);
            peers.add(RpcJsonMapper.connectedPeerJson(
                    route.peerId(), resolveDisplayName(route), route.lastSeen(), true, pathStatus, connected));
        }
        return CompletableFuture.completedFuture(new JsonRpcResponse.Success(request.id(), peers.build()));
    }

    // ==================================================================== shared helpers

    private static final class UnknownConversationException extends Exception {
        UnknownConversationException(String conversationId) {
            super("unknown conversation: " + conversationId);
        }
    }

    /**
     * F-11b: resolves the remote peer ID of a persisted {@code DIRECT} conversation from storage
     * ({@code Conversation.name}) rather than parsing {@code direct-<A>-<B>} strings.
     */
    private PeerId resolveOtherPartyOfDirectConversation(String conversationId)
            throws JsonRpcParamException, UnknownConversationException {
        Conversation conversation = storage.getConversation(conversationId);
        if (conversation == null) {
            conversation = ensureConversationForKnownContact(conversationId);
        }
        if (conversation == null) {
            throw new UnknownConversationException(conversationId);
        }
        if (conversation.type() != ConversationType.DIRECT) {
            throw new JsonRpcParamException("\"conversationId\" is not a direct conversation");
        }
        String remotePeer = conversation.name();
        if (remotePeer == null || remotePeer.isBlank()) {
            throw new JsonRpcParamException("direct conversation has no peer id: " + conversationId);
        }
        if (remotePeer.equals(sessionManager.localPeerId().value())) {
            throw new JsonRpcParamException("\"conversationId\" cannot target this daemon's own peer id");
        }
        return PeerId.of(remotePeer);
    }

    /**
     * Auto-seeds a missing {@code DIRECT} conversation row if {@code conversationId} matches an
     * already-saved contact from a pre-F-11b database where {@code contacts.add} did not yet
     * eagerly create {@code conversations} rows.
     */
    private Conversation ensureConversationForKnownContact(String conversationId) {
        if (conversationId == null || !conversationId.startsWith("direct-")) {
            return null;
        }
        PeerId own = sessionManager.localPeerId();
        for (Contact contact : storage.listContacts()) {
            if (!contact.peerId().equals(own)
                    && ConversationIds.direct(own, contact.peerId()).equals(conversationId)) {
                Conversation seeded = new Conversation(
                        conversationId, ConversationType.DIRECT, contact.peerId().value(), clock.getAsLong());
                storage.saveConversation(seeded);
                return seeded;
            }
        }
        return null;
    }

    private PreKeyBundle decodeBundleIfPresent(PeerRoute route) {
        if (route == null || !route.hasPreKeyBundle()) {
            return null;
        }
        try {
            return PreKeyBundleCodec.decode(route.preKeyBundle(), bundleSelectionRandom);
        } catch (InvalidKeyException e) {
            // A corrupted/unparseable stored bundle must not crash a send -- sendChatMessage/
            // sendFile already treat a null bundle as "no session to establish speculatively,"
            // exactly the behavior a genuinely-absent bundle produces, so falling back to that is
            // strictly safer than failing a request over a bundle that was never going to be used
            // unless a session didn't already exist anyway.
            log.warn("stored pre-key bundle for {} failed to decode", route.peerId(), e);
            return null;
        }
    }

    private String resolveDisplayName(PeerRoute route) {
        Contact contact = storage.getContact(route.peerId());
        if (contact != null && contact.displayName() != null) {
            return contact.displayName();
        }
        return route.displayName();
    }

    private JsonObject buildNetworkStatusJson() {
        PeerId localPeerId = sessionManager.localPeerId();
        String displayName;
        try {
            displayName = identityService.loadIdentity().displayName();
        } catch (IdentityNotFoundException e) {
            // See class Javadoc's construction-order note -- should not be reachable, but this is
            // an event-emission/read path with no caller to report an RPC error to, so this
            // resolves to null rather than throwing out of onNetworkStatusChanged.
            displayName = null;
        }
        int connectedPeerCount = 0;
        for (PeerRoute route : routingTable.list()) {
            if (sessionManager.hasSession(route.peerId())) {
                connectedPeerCount++;
            }
        }
        Supplier<RelayManager.Status> statusSupplier = this.relayStatusSupplier;
        RelayManager.Status relayStatus = statusSupplier != null ? statusSupplier.get() : null;
        boolean relayConnected = sessionManager.isRelayConnected();
        String relayState;
        String activeRelay;
        if (relayStatus != null) {
            relayState = relayStatus.state().name();
            activeRelay = relayStatus.activeRelay();
        } else {
            relayState = (relayConnected
                    ? RelayState.CONNECTED
                    : (sessionManager.hasRelayConfigured() ? RelayState.CONNECTING : RelayState.NONE_CONFIGURED))
                    .name();
            activeRelay = sessionManager.activeRelayMultiaddr();
        }
        long lastPublishMillis = lastDiscoveryPublishMillisSupplier.getAsLong();
        Long lastDiscoveryPublishAt = lastPublishMillis > 0 ? lastPublishMillis : null;
        return RpcJsonMapper.networkStatusJson(localPeerId, displayName, network.listenAddresses(),
                relayConnected, connectedPeerCount, relayState, activeRelay, lastDiscoveryPublishAt);
    }

    private void broadcastEvent(String eventName, JsonValue params) {
        EventBroadcaster broadcaster = this.eventBroadcaster;
        if (broadcaster == null) {
            return; // not yet attached -- e.g. a unit test exercising this router standalone
        }
        JsonObject envelope = JsonObject.builder()
                .put("jsonrpc", "2.0")
                .put("method", eventName)
                .put("params", params)
                .build();
        broadcaster.broadcast(JsonCodec.write(envelope));
    }

    // ==================================================================== DaemonEventListener
    //
    // Five callbacks; three map directly onto architecture-spec.md §7's own named push events
    // (event.message.received, event.transfer.progress, event.network.statusChanged). The other
    // two -- onDeliveryStateChanged, onFileOfferReceived -- have no §7 precedent at all: that
    // table predates M6g-3's finalized DaemonEventListener interface (this document's own header
    // says it was written "between M6f (done) and M6g (next)"), so it could not have named
    // callbacks that didn't exist yet. Forwarding all five, not just the three §7 happens to
    // name, is a deliberate completeness decision, not scope creep -- dropping either would leave
    // a real, already-built SessionManager capability with no way to reach a client at all: a UI
    // has no way to show delivery ticks without event.message.deliveryStateChanged, and no way to
    // even learn a file offer arrived (to decide whether to call files.accept) without
    // event.file.offerReceived.

    @Override
    public void onMessageReceived(Message message) {
        broadcastEvent("event.message.received", RpcJsonMapper.messageJson(message));
    }

    @Override
    public void onDeliveryStateChanged(String messageId, DeliveryState newState) {
        onDeliveryStateChanged(messageId, newState, null);
    }

    @Override
    public void onDeliveryStateChanged(String messageId, DeliveryState newState, String failureReason) {
        JsonObject.Builder params = JsonObject.builder()
                .put("messageId", messageId)
                .put("state", newState.name());
        if (failureReason != null) {
            params.put("failureReason", failureReason);
        }
        broadcastEvent("event.message.deliveryStateChanged", params.build());
    }

    @Override
    public void onFileOfferReceived(String transferId, PeerId sender, String fileName, long fileSize) {
        JsonObject params = JsonObject.builder()
                .put("transferId", transferId)
                .put("senderPeerId", sender.value())
                .put("fileName", fileName)
                .put("fileSize", fileSize)
                .build();
        broadcastEvent("event.file.offerReceived", params);
    }

    @Override
    public void onFileTransferProgress(String transferId, int chunksReceived, int totalChunks, TransferState state) {
        JsonObject params = JsonObject.builder()
                .put("transferId", transferId)
                .put("chunksReceived", chunksReceived)
                .put("totalChunks", totalChunks)
                .put("state", state.name())
                .build();
        broadcastEvent("event.transfer.progress", params);
    }

    @Override
    public void onNetworkStatusChanged() {
        if (eventBroadcaster == null) {
            return; // nobody to notify yet
        }
        if (lifecycleState == DaemonLifecycleState.READY && sessionManager == null) {
            return; // runtime still being attached; the next status change will broadcast
        }
        broadcastEvent("event.network.statusChanged", currentLifecycleNetworkStatusJson());
    }

    @Override
    public void onPeerIdentityChanged(PeerId peer, String direction) {
        JsonObject params = JsonObject.builder()
                .put("peerId", peer.value())
                .put("direction", direction == null ? "UNKNOWN" : direction)
                .build();
        broadcastEvent("event.security.identityChanged", params);
    }

    @Override
    public void onMessageUnreadable(PeerId peer) {
        broadcastEvent("event.message.unreadable", JsonObject.builder().put("peerId", peer.value()).build());
    }
}
