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
import com.p2pchat.daemon.discovery.DiscoveryClient;
import com.p2pchat.daemon.discovery.DiscoveryPublisher;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.rpc.JsonRpcRouter;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.FileTransferHandler;
import com.p2pchat.daemon.session.ForwardingDaemonEventListener;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.daemon.ws.DaemonWebSocketServer;
import com.p2pchat.daemon.ws.RpcAuthToken;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.IdentityService;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.network.DialableAddressResolver;
import com.p2pchat.network.Libp2pNetworkService;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.StorageService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The daemon's real entry point (pre-m6h-hardening-plan.md A-4e / M6h): a composition root that
 * builds every component, wires them together, and runs until interrupted. Unlike the milestone
 * demo {@code Main}s, it takes no positional arguments; everything comes from {@link ConfigLoader}.
 *
 * <p><b>Phases</b>, in order, each logged: load config, open identity and storage, start the
 * network (the relay dial happens in the background and never blocks this), build the discovery
 * client/publisher, build the JSON-RPC router and WebSocket server, announce, then wait.
 * Anything started is registered for shutdown, so a failure part-way through, or Ctrl+C, releases
 * everything that was acquired, in reverse order.
 *
 * <p><b>Deliberate v1 simplifications</b>, each tracked in the hardening plan rather than hidden:
 * <ul>
 *   <li>First run creates the identity automatically from {@code identity.displayName} (default
 *       "anonymous"); the "start uninitialized, create over RPC" flow is F-11a.
 *   <li>Pre-key lifecycle (F-9): {@link PreKeyManager} maintains a 20-key OPK pool, tops up below
 *       the low-water mark (cooldown rate-limited), and rotates signed/Kyber pre-keys every 7 days
 *       (with 30-day retention).
 *   <li>Exactly one relay is used (the first configured); an invite's own discovery address
 *       ({@code d}) is not yet honoured: lookups always go to the configured relay (A-4d item 1,
 *       A-4b).
 *   <li>Logging is {@code System.out} with a {@code [daemon]} prefix; a logging framework is F-11d.
 * </ul>
 */
public final class DaemonMain {

    /** The WebSocket path from architecture-spec §7: {@code ws://127.0.0.1:<port>/v1?token=...}. */
    static final String RPC_PATH = "/v1";

    private DaemonMain() {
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

        Deque<AutoCloseable> resources = new ArrayDeque<>();
        AtomicBoolean shutDown = new AtomicBoolean();
        Runnable shutdown = () -> {
            if (!shutDown.compareAndSet(false, true)) {
                return;
            }
            log("shutting down");
            while (!resources.isEmpty()) {
                try {
                    resources.pop().close();
                } catch (Exception e) {
                    System.err.println("[daemon] error while shutting down: " + e);
                }
            }
        };
        Runtime.getRuntime().addShutdownHook(new Thread(shutdown, "daemon-shutdown"));

        try {
            runDaemon(loaded, resources);
        } catch (Exception e) {
            System.err.println("[daemon] fatal: " + e);
            shutdown.run();
            return 1;
        }

        try {
            Thread.currentThread().join(); // run until the JVM is told to stop
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        shutdown.run();
        return 0;
    }

    private static void runDaemon(ConfigLoader.Loaded loaded, Deque<AutoCloseable> resources) throws Exception {
        DaemonConfig config = loaded.config();
        Path dataDir = config.dataDir();

        // Phase 1: configuration
        log("configuration: " + loaded.configFile() + (loaded.createdDefaultFile() ? " (created with defaults)" : ""));
        for (String warning : loaded.warnings()) {
            log("warning: " + warning);
        }
        log("data directory: " + dataDir);
        Files.createDirectories(dataDir);

        // Phase 2: identity and storage
        IdentityService identityService = new JavaIdentityService(dataDir);
        Identity identity;
        if (identityService.hasIdentity()) {
            identity = identityService.loadIdentity();
        } else {
            identity = identityService.createIdentity(config.displayName());
            log("created a new identity for \"" + identity.displayName() + "\"");
        }
        byte[] identitySeed = identityService.rawPrivateKeySeed();
        byte[] rawPublicKey = Ed25519RecordKeys.rawPublicKeyFromX509(identity.publicKey());

        SignalIdentity signalIdentity = SignalIdentityVault.loadOrCreate(dataDir);
        SqliteDatabase database = SqliteDatabase.openOrCreate(dataDir);
        resources.push(database);
        var signalStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(database, signalIdentity.keyPair(), signalIdentity.registrationId()));
        StorageService storage = new SqliteStorageService(database);

        // Phase 3: network and sessions. SessionManager.start never blocks on the relay (A-4c).
        PeerNetworkService network = new Libp2pNetworkService();
        ForwardingDaemonEventListener listener = new ForwardingDaemonEventListener();
        FileTransferHandler fileTransferHandler = new DefaultFileTransferHandler(storage, listener,
                DefaultFileTransferHandler.DEFAULT_OUTGOING_TRANSFER_TTL, config.maxAcceptedFileSizeBytes());
        SessionManager sessions = new SessionManager(network, storage, signalStore, fileTransferHandler, listener);

        String relay = config.primaryRelay();
        PreKeyManager preKeyManager = new PreKeyManager(signalStore);
        if (relay != null) {
            // F-9: ensure the OPK pool, signed EC pre-key, and Kyber last-resort pre-key exist
            // before accepting connections; idempotent across restarts and republishes.
            preKeyManager.ensurePoolReadyAndEncode();
        }

        sessions.start(config.listenPort(), identitySeed, relay);
        resources.push(sessions::close);
        String ownAddress = DialableAddressResolver.resolve(network.listenAddresses());
        log("peer id: " + sessions.localPeerId().value());

        // Phase 4: discovery (only meaningful with a relay, which hosts the discovery service)
        DiscoveryClient discovery = null;
        DiscoveryPublisher publisher = null;
        if (relay != null) {
            discovery = new DiscoveryClient(relay, network::connectToDiscovery,
                    Duration.ofSeconds(3), Duration.ofSeconds(3));
            resources.push(discovery);
            Duration ttl = Duration.ofHours(config.recordTtlHours());
            publisher = new DiscoveryPublisher(discovery, () -> {
                byte[] poolBytes = preKeyManager.ensurePoolReadyAndEncode();
                long sequence = storage.nextDaemonSequence("discovery.sequence");
                long now = System.currentTimeMillis();
                DiscoveryRecord record = new DiscoveryRecord(
                        List.of(ownAddress), poolBytes, relay, now + ttl.toMillis(), sequence, now);
                return DiscoveryRecordCodec.encodeSigned(record, rawPublicKey, identitySeed);
            }, Duration.ofHours(config.refreshHours()), Duration.ofSeconds(2), Duration.ofSeconds(60),
                    DaemonMain::log);
            resources.push(publisher);
            DiscoveryPublisher publisherForHook = publisher;
            sessions.setPreKeyConsumedHook(
                    () -> preKeyManager.maybeReplenishAfterConsume(publisherForHook::requestPublish));
            // The relay's registry is in memory: when our relay session (re)connects, our record may
            // be gone, so republish immediately instead of waiting for the next refresh.
            listener.setNetworkStatusHook(() -> {
                if (sessions.isRelayConnected()) {
                    publisherForHook.requestPublish();
                }
            });
            publisher.start();
        } else {
            log("no relay configured: running direct-only. Adding contacts needs a relay's discovery "
                    + "service, so contacts.add will report NO_DISCOVERY_SERVER until one is configured.");
        }

        // Phase 5: JSON-RPC
        PeerRoutingTable routingTable = new PeerRoutingTable(storage);
        DiscoveryClient lookupClient = discovery;
        ContactService contactService = new ContactService(
                targetPeerId -> lookupClient != null
                        ? lookupClient.lookup(targetPeerId)
                        : java.util.concurrent.CompletableFuture.failedFuture(
                                new IllegalStateException("no relay (discovery server) configured")),
                storage, routingTable, relay);
        JsonRpcRouter router = new JsonRpcRouter(
                identityService, dataDir, sessions, network, storage, routingTable, contactService);
        router.setInviteDiscoveryAddress(relay);
        listener.setDelegate(router);

        Files.createDirectories(config.tokenFile().toAbsolutePath().getParent());
        String token = RpcAuthToken.generateAndPersist(config.tokenFile());
        DaemonWebSocketServer rpcServer =
                new DaemonWebSocketServer(RPC_PATH, router, config.allowedOrigins(), token);
        router.attachEventBroadcaster(rpcServer::broadcast);
        rpcServer.start(config.rpcPort());
        resources.push(rpcServer);

        // Phase 6: announce
        String inviteCode = InviteCodeCodec.encode(
                new InviteCode(sessions.localPeerId(), relay, identity.displayName()));
        log("display name: " + identity.displayName());
        log("listening on: " + ownAddress);
        log(relay != null ? "relay: " + relay + " (connecting in the background)" : "relay: none (direct-only)");
        log("RPC: ws://127.0.0.1:" + config.rpcPort() + RPC_PATH + "  (token in " + config.tokenFile() + ")");
        log("invite code: " + inviteCode);
        log("ready. Press Ctrl+C to stop.");
    }

    private static void log(String message) {
        System.out.println("[daemon] " + message);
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
                  -h, --help            show this help

                Environment: P2PCHAT_CONFIG, P2PCHAT_DATA_DIR.
                Precedence: command-line flag > environment variable > config file > default.
                """);
    }
}
