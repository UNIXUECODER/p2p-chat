package com.p2pchat.daemon;

import com.p2pchat.crypto.SignalIdentity;
import com.p2pchat.crypto.SignalIdentityVault;
import com.p2pchat.daemon.config.ConfigException;
import com.p2pchat.daemon.config.ConfigLoader;
import com.p2pchat.daemon.config.DaemonConfig;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.contact.InviteCode;
import com.p2pchat.daemon.contact.InviteCodeCodec;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.discovery.DiscoveryClientPool;
import com.p2pchat.daemon.discovery.DiscoveryPublisher;
import com.p2pchat.daemon.relay.RelayManager;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.rpc.JsonRpcRouter;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.FileTransferHandler;
import com.p2pchat.daemon.session.ForwardingDaemonEventListener;
import com.p2pchat.daemon.session.OutboxWorker;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.daemon.ws.DaemonWebSocketServer;
import com.p2pchat.daemon.ws.RpcAuthToken;
import com.p2pchat.discovery.DiscoveryHandles;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.IdentityService;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.model.security.VaultKeyManager;
import com.p2pchat.network.DialableAddressResolver;
import com.p2pchat.network.ForeignRelayPool;
import com.p2pchat.network.Libp2pNetworkService;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Production composition root for {@code node-daemon}.
 *
 * <p>Loads configuration via {@link ConfigLoader}, starts the authenticated loopback WebSocket
 * JSON-RPC v1 server and HTTP {@code /health} endpoint, and transitions cleanly across
 * {@code UNINITIALIZED} (fresh data dir awaiting {@code identity.create}), {@code LOCKED}
 * (passphrase-protected key vault awaiting {@code vault.unlock}), and {@code READY} (active
 * libp2p host, {@link RelayManager}, {@link ForeignRelayPool}, {@link DiscoveryPublisher},
 * {@link PreKeyManager}, {@link OutboxWorker}, and {@link SessionManager}).
 */
public final class DaemonMain {

    /** The WebSocket path from architecture-spec §7: {@code ws://127.0.0.1:<port>/v1?token=...}. */
    static final String RPC_PATH = "/v1";

    /** Caps published record TTL 12h below DiscoveryRegistry's 7-day (168h) ceiling so existing 168h config.json files never fail on client clock skew. */
    public static final Duration MAX_PUBLISHED_RECORD_TTL = Duration.ofHours(156);

    public static Duration clampPublishedRecordTtl(Duration configuredTtl) {
        return configuredTtl.compareTo(MAX_PUBLISHED_RECORD_TTL) > 0 ? MAX_PUBLISHED_RECORD_TTL : configuredTtl;
    }

    private static volatile Logger log;

    private DaemonMain() {
    }

    /** Clean lifecycle handle for both {@link #main} and programmatic integration/E2E tests. */
    static final class RunningDaemon implements AutoCloseable {
        private final JsonRpcRouter router;
        private final DaemonWebSocketServer rpcServer;
        private final AutoCloseable shutdownAction;
        private volatile SessionManager sessionManager;
        private volatile RelayManager relayManager;
        private volatile OutboxWorker outboxWorker;

        RunningDaemon(JsonRpcRouter router, DaemonWebSocketServer rpcServer, AutoCloseable shutdownAction) {
            this.router = router;
            this.rpcServer = rpcServer;
            this.shutdownAction = shutdownAction;
        }

        JsonRpcRouter router() {
            return router;
        }

        DaemonWebSocketServer rpcServer() {
            return rpcServer;
        }

        SessionManager sessionManager() {
            return sessionManager;
        }

        RelayManager relayManager() {
            return relayManager;
        }

        OutboxWorker outboxWorker() {
            return outboxWorker;
        }

        @Override
        public void close() throws Exception {
            shutdownAction.close();
        }
    }

    public static void main(String[] args) {
        int exitCode = run(args);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /** Returns only when the daemon stops: 0 after {@code --help} or a clean stop, non-zero on failure. */
    static int run(String[] args) {
        for (String arg : args) {
            if (arg.equals("--help") || arg.equals("-h")) {
                printUsage();
                return 0;
            }
        }

        ConfigLoader.Loaded loaded;
        try {
            loaded = ConfigLoader.load(args, System.getenv(), Path.of(System.getProperty("user.home")));
        } catch (ConfigException e) {
            System.err.println("[daemon] configuration error: " + e.getMessage());
            return 2;
        }

        System.setProperty("p2pchat.logDir", loaded.config().dataDir().resolve("logs").toString());
        Logger logger = logger();
        RunningDaemon daemon;
        try {
            daemon = startLoaded(loaded, logger);
        } catch (Exception e) {
            logger.error("fatal startup failure", e);
            return 1;
        }

        Thread shutdownThread = new Thread(() -> {
            try {
                daemon.close();
            } catch (Exception e) {
                logger.error("error while shutting down", e);
            }
        }, "daemon-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownThread);

        try {
            Thread.currentThread().join(); // run until the JVM is told to stop
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownThread);
        } catch (IllegalStateException ignored) {
            // JVM shutdown already in progress
        }
        try {
            daemon.close();
        } catch (Exception e) {
            logger.error("error while shutting down", e);
        }
        return 0;
    }

    static RunningDaemon startLoaded(ConfigLoader.Loaded loaded) throws Exception {
        System.setProperty("p2pchat.logDir", loaded.config().dataDir().resolve("logs").toString());
        return startLoaded(loaded, logger());
    }

    private static RunningDaemon startLoaded(ConfigLoader.Loaded loaded, Logger logger) throws Exception {
        Deque<AutoCloseable> resources = new ArrayDeque<>();
        Object resourcesLock = new Object();
        AtomicReference<DaemonWebSocketServer> rpcServerRef = new AtomicReference<>();
        AtomicBoolean shutDown = new AtomicBoolean();
        AutoCloseable shutdown = () -> {
            if (!shutDown.compareAndSet(false, true)) {
                return;
            }
            logger.info("shutting down");
            DaemonWebSocketServer server = rpcServerRef.getAndSet(null);
            if (server != null) {
                try {
                    server.close();
                } catch (Exception e) {
                    logger.warn("error while closing RPC server", e);
                }
            }
            synchronized (resourcesLock) {
                while (!resources.isEmpty()) {
                    try {
                        resources.pop().close();
                    } catch (Exception e) {
                        logger.warn("error while closing daemon resource", e);
                    }
                }
            }
        };

        try {
            DaemonConfig config = loaded.config();
            Path dataDir = config.dataDir();

            // Phase 1: configuration & WebSocket bootstrap
            logger.info("configuration: {}{}",
                    loaded.configFile(), loaded.createdDefaultFile() ? " (created with defaults)" : "");
            for (String warning : loaded.warnings()) {
                logger.warn("config warning: {}", warning);
            }
            logger.info("data directory: {}", dataDir);
            Files.createDirectories(dataDir);
            Files.createDirectories(config.tokenFile().toAbsolutePath().getParent());

            ForwardingDaemonEventListener listener = new ForwardingDaemonEventListener();
            JavaIdentityService identityService = new JavaIdentityService(dataDir);
            AtomicReference<RunningDaemon> runningRef = new AtomicReference<>();
            AtomicReference<JsonRpcRouter> routerRef = new AtomicReference<>();

            boolean hasIdentity = identityService.hasIdentity();
            boolean startLocked = hasIdentity
                    && VaultKeyManager.isPassphraseProtected(dataDir)
                    && (loaded.vaultPassphrase() == null || loaded.vaultPassphrase().isEmpty());

            JsonRpcRouter router;
            if (startLocked) {
                router = JsonRpcRouter.locked(identityService, dataDir, vaultMasterKey -> {
                    identityService.setVaultMasterKey(vaultMasterKey);
                    Identity existing = identityService.loadIdentity();
                    return initializeReadyRuntime(config, dataDir, existing, vaultMasterKey, listener,
                            routerRef.get(), runningRef, resources, resourcesLock, logger);
                });
            } else {
                router = JsonRpcRouter.uninitialized(identityService, dataDir, identity -> {
                    byte[] vaultMasterKey = VaultKeyManager.loadOrCreateUnlockedMasterKey(dataDir);
                    identityService.setVaultMasterKey(vaultMasterKey);
                    return initializeReadyRuntime(config, dataDir, identity, vaultMasterKey, listener,
                            routerRef.get(), runningRef, resources, resourcesLock, logger);
                });
            }
            router.setConfiguredDefaultDisplayName(config.displayName());
            routerRef.set(router);
            listener.setDelegate(router);

            String token = RpcAuthToken.generateAndPersist(config.tokenFile());
            DaemonWebSocketServer rpcServer = new DaemonWebSocketServer(
                    RPC_PATH,
                    router,
                    config.allowedOrigins(),
                    token,
                    () -> "{\"status\":\"ok\",\"state\":\"" + router.lifecycleState().name() + "\"}");
            rpcServerRef.set(rpcServer);
            router.attachEventBroadcaster(rpcServer::broadcast);

            RunningDaemon running = new RunningDaemon(router, rpcServer, shutdown);
            runningRef.set(running);

            if (hasIdentity) {
                if (startLocked) {
                    logger.info("daemon starting in LOCKED state — call vault.unlock over RPC to unlock key vault");
                } else {
                    byte[] vaultMasterKey = VaultKeyManager.isPassphraseProtected(dataDir)
                            ? VaultKeyManager.unlockWithPassphrase(dataDir, loaded.vaultPassphrase().toCharArray())
                            : VaultKeyManager.loadOrCreateUnlockedMasterKey(dataDir);
                    identityService.setVaultMasterKey(vaultMasterKey);
                    router.setActiveVaultMasterKey(vaultMasterKey);
                    Identity existing = identityService.loadIdentity();
                    initializeReadyRuntime(config, dataDir, existing, vaultMasterKey, listener, router,
                            runningRef, resources, resourcesLock, logger);
                }
            } else {
                logger.info("daemon starting in UNINITIALIZED state — call identity.create over RPC to initialize");
            }

            rpcServer.start(config.rpcPort());
            logger.info("RPC: ws://127.0.0.1:{}{} (token in {})", config.rpcPort(), RPC_PATH, config.tokenFile());
            logger.info("{} ready. Press Ctrl+C to stop.", router.lifecycleState().name());
            return running;
        } catch (Exception e) {
            shutdown.close();
            throw e;
        }
    }

    private static com.p2pchat.model.PeerId initializeReadyRuntime(
            DaemonConfig config,
            Path dataDir,
            Identity identity,
            byte[] vaultMasterKey,
            ForwardingDaemonEventListener listener,
            JsonRpcRouter router,
            AtomicReference<RunningDaemon> runningRef,
            Deque<AutoCloseable> resources,
            Object resourcesLock,
            Logger logger) throws Exception {
        int initialResourceCount;
        synchronized (resourcesLock) {
            initialResourceCount = resources.size();
        }
        try {
            byte[] identitySeed = new JavaIdentityService(dataDir, vaultMasterKey).rawPrivateKeySeed();
        byte[] rawPublicKey = Ed25519RecordKeys.rawPublicKeyFromX509(identity.publicKey());

        SignalIdentity signalIdentity = SignalIdentityVault.loadOrCreate(dataDir, vaultMasterKey);
        router.setActiveVaultMasterKey(vaultMasterKey);
        SqliteDatabase database = SqliteDatabase.openOrCreate(dataDir);
        pushResource(resources, resourcesLock, database);
        var signalStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(database, signalIdentity.keyPair(), signalIdentity.registrationId()));
        StorageService storage = new SqliteStorageService(database);

        PeerNetworkService network = new Libp2pNetworkService();
        DefaultFileTransferHandler defaultFileTransferHandler = new DefaultFileTransferHandler(storage, listener,
                DefaultFileTransferHandler.DEFAULT_OUTGOING_TRANSFER_TTL, config.maxAcceptedFileSizeBytes());
        FileTransferHandler fileTransferHandler = defaultFileTransferHandler;
        SessionManager sessions = new SessionManager(network, storage, signalStore, fileTransferHandler, listener);
        AtomicReference<OutboxWorker> outboxRef = new AtomicReference<>();
        RelayManager relayManager = new RelayManager(
                network,
                config.relays(),
                storage,
                sessions.relayDownstreamHandler(),
                sessions::handleStoredAck,
                () -> {
                    listener.onNetworkStatusChanged();
                    OutboxWorker worker = outboxRef.get();
                    if (worker != null && sessions.isRelayConnected()) {
                        worker.onRelayConnected();
                    }
                },
                () -> { },
                RelayManager.DEFAULT_CONNECT_TIMEOUT,
                Duration.ofSeconds(config.failoverAfterSeconds()),
                DaemonMain::log);

        PreKeyManager preKeyManager = new PreKeyManager(signalStore);
        if (relayManager.hasConfiguredRelays()) {
            preKeyManager.ensurePoolReadyAndEncode();
        }

        sessions.start(config.listenPort(), identitySeed,
                relayManager.hasConfiguredRelays()
                        ? (java.util.function.Supplier<com.p2pchat.network.RelaySession>) relayManager::activeSession
                        : null);
        pushResource(resources, resourcesLock, sessions::close);
        ForeignRelayPool foreignRelayPool = new ForeignRelayPool(
                network, sessions::handleStoredAck, sessions::handleForeignRelayDeliveredFrame);
        sessions.setForeignRelayPool(foreignRelayPool);
        pushResource(resources, resourcesLock, foreignRelayPool);
        pushResource(resources, resourcesLock, relayManager);
        String ownAddress = DialableAddressResolver.resolve(network.listenAddresses());
        logger.info("peer id: {}", sessions.localPeerId().value());

        DiscoveryClientPool discoveryPool = new DiscoveryClientPool(
                network::connectToDiscovery, Duration.ofSeconds(10), Duration.ofSeconds(10));
        pushResource(resources, resourcesLock, discoveryPool);

        DiscoveryPublisher publisher = null;
        if (relayManager.hasConfiguredRelays()) {
            Duration ttl = clampPublishedRecordTtl(Duration.ofHours(config.recordTtlHours()));
            DiscoveryPublisher.PublishTarget publishTarget = new DiscoveryPublisher.PublishTarget() {
                @Override
                public String targetAddress() {
                    return relayManager.activeRelay();
                }

                @Override
                public java.util.concurrent.CompletableFuture<Void> publish(byte[] signedRecord) {
                    return discoveryPool.publishAndVerify(relayManager.activeRelay(), signedRecord);
                }
            };
            publisher = new DiscoveryPublisher(publishTarget, () -> {
                String activeRelay = relayManager.activeRelay();
                if (activeRelay == null) {
                    throw new IllegalStateException("no active relay selected yet");
                }
                byte[] poolBytes = preKeyManager.ensurePoolReadyAndEncode();
                long sequence = storage.nextDaemonSequence("discovery.sequence");
                long now = System.currentTimeMillis();
                DiscoveryRecord record = new DiscoveryRecord(
                        List.of(ownAddress), poolBytes, activeRelay, now + ttl.toMillis(), sequence, now);
                String localHandle = DiscoveryHandles.normalizeOrNull(storage.getDaemonState("identity.handle"));
                var extensions = DiscoveryHandles.buildExtensions(localHandle, identity.displayName());
                return DiscoveryRecordCodec.encodeSigned(record, rawPublicKey, identitySeed, extensions);
            }, Duration.ofHours(config.refreshHours()), Duration.ofSeconds(2), Duration.ofSeconds(60),
                    DaemonMain::log, listener::onNetworkStatusChanged);
            pushResource(resources, resourcesLock, publisher);
            DiscoveryPublisher publisherForHook = publisher;
            sessions.setPreKeyConsumedHook(
                    () -> preKeyManager.onPreKeyMessage(publisherForHook::requestPublish));
            relayManager.setOnRelayChanged(publisherForHook::requestPublish);
            relayManager.startAsync();
            publisher.start();
        } else {
            relayManager.startAsync();
            logger.info("no relay configured: running direct-only");
        }

        PeerRoutingTable routingTable = new PeerRoutingTable(storage);
        sessions.setRouteLookup(routingTable::get);
        ContactService contactService = ContactService.withDynamicRelay(
                discoveryPool::lookup,
                storage,
                routingTable,
                relayManager::activeRelay,
                ContactService.DEFAULT_LOOKUP_TIMEOUT,
                System::currentTimeMillis);
        contactService.setOwnPeerId(sessions.localPeerId());
        pushResource(resources, resourcesLock, contactService);
        sessions.setLocalProfileSupplier(() -> new SessionManager.LocalProfile(
                identity.displayName(),
                DiscoveryHandles.normalizeOrNull(storage.getDaemonState("identity.handle"))));
        sessions.setInboundPeerHydrationHook(peer ->
                contactService.hydrateInboundPeerProfile(peer, listener::onNetworkStatusChanged));

        OutboxWorker outboxWorker = new OutboxWorker(
                storage, sessions, routingTable, listener, contactService::refreshRoute, DaemonMain::log);
        outboxRef.set(outboxWorker);
        pushResource(resources, resourcesLock, outboxWorker);
        sessions.setSessionEstablishedHook(outboxWorker::triggerNow);
        sessions.setResendRequestedHook(outboxWorker::triggerNow);
        sessions.setRepairTargetLookup(peer -> contactService.refreshRoute(peer).thenApply(route -> {
            if (route == null || route.preKeyBundle() == null) {
                return null;
            }
            try {
                return new SessionManager.RepairTarget(
                        com.p2pchat.crypto.PreKeyBundleCodec.decode(
                                route.preKeyBundle(), new java.security.SecureRandom()),
                        route.directMultiaddr(), route.relayMultiaddr());
            } catch (org.signal.libsignal.protocol.InvalidKeyException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }));
        outboxWorker.start();
        if (sessions.isRelayConnected()) {
            outboxWorker.onRelayConnected();
        }

        java.util.concurrent.ScheduledExecutorService transferHousekeeper =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread thread = new Thread(r, "file-transfer-housekeeper");
                    thread.setDaemon(true);
                    return thread;
                });
        transferHousekeeper.scheduleWithFixedDelay(() -> {
            try {
                defaultFileTransferHandler.expirePendingOffers();
                defaultFileTransferHandler.retryStalledIncomingWindows(15_000L, 4);
                defaultFileTransferHandler.nudgeUnconfirmedOutgoing(15_000L);
            } catch (Exception e) {
                logger.debug("file-transfer housekeeping sweep error", e);
            }
        }, 15L, 15L, java.util.concurrent.TimeUnit.SECONDS);
        pushResource(resources, resourcesLock, transferHousekeeper::shutdownNow);

        router.setInviteDiscoveryAddressSupplier(relayManager::activeRelay);
        router.setRelayStatusSupplier(relayManager::status);
        router.setLastDiscoveryPublishMillisSupplier(
                publisher != null ? publisher::lastSuccessMillis : () -> 0L);
        if (publisher != null) {
            router.setDiscoveryRepublishTrigger(publisher::requestPublish);
            router.setDiscoveryPublishAction(publisher::publishNow);
        }
        router.completeInitialization(sessions, network, storage, routingTable, contactService, outboxWorker);

        RunningDaemon running = runningRef.get();
        if (running != null) {
            running.sessionManager = sessions;
            running.relayManager = relayManager;
            running.outboxWorker = outboxWorker;
        }

        String initialRelay = relayManager.activeRelay();
        String inviteCode = InviteCodeCodec.encode(
                new InviteCode(sessions.localPeerId(), initialRelay, identity.displayName()));
        logger.info("display name: {}", identity.displayName());
        logger.info("listening on: {}", ownAddress);
        logger.info(initialRelay != null
                ? "relay: {} (connecting in background)"
                : "relay: none (direct-only)", initialRelay);
        logger.info("invite code: {}", inviteCode);
        return sessions.localPeerId();
        } catch (Exception e) {
            synchronized (resourcesLock) {
                while (resources.size() > initialResourceCount) {
                    try {
                        resources.pop().close();
                    } catch (Exception closeEx) {
                        logger.warn("error while rolling back daemon resource after failed startup", closeEx);
                    }
                }
            }
            throw e;
        }
    }

    private static void pushResource(Deque<AutoCloseable> resources, Object lock, AutoCloseable closeable) {
        synchronized (lock) {
            resources.push(closeable);
        }
    }

    private static Logger logger() {
        Logger current = log;
        if (current == null) {
            current = LoggerFactory.getLogger(DaemonMain.class);
            log = current;
        }
        return current;
    }

    private static void log(String message) {
        logger().info("{}", message);
    }

    private static void printUsage() {
        System.out.println("""
                Usage: node-daemon [options]

                  --config <file>       config file (default: <data-dir>/config.json, created on first run)
                  --data-dir <dir>      data directory (default: ~/.p2p-chat)
                  --listen-port <n>     libp2p listen port (default 9300)
                  --rpc-port <n>        JSON-RPC WebSocket port on 127.0.0.1 (default 9400)
                  --relay <multiaddr>   relay to use, e.g. /ip4/1.2.3.4/tcp/9100/p2p/12D3Koo...
                                        (overrides the config file's relay list)
                  --vault-passphrase <p> optional passphrase to unlock a passphrase-protected vault at startup
                  -h, --help            show this help

                Environment: P2PCHAT_CONFIG, P2PCHAT_DATA_DIR, P2PCHAT_VAULT_PASSPHRASE.
                Precedence: command-line flag > environment variable > config file > default.
                """);
    }
}
