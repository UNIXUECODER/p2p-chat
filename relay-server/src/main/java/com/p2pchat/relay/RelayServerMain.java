package com.p2pchat.relay;

import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.IdentityService;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.network.DialableAddressResolver;
import com.p2pchat.network.Libp2pNetworkService;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.storage.MigrationRunner;
import com.p2pchat.storage.SqliteDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Standalone, cloud-deployable relay and discovery server.
 *
 * <p>Supports CLI flags and environment variables for cross-network / VPS / Docker deployments:
 * <ul>
 *   <li>{@code --port <n>} / {@code P2PCHAT_RELAY_PORT} (default {@code 9100})
 *   <li>{@code --data-dir <dir>} / {@code P2PCHAT_RELAY_DATA_DIR} (default {@code .p2p-chat-relay-data})
 *   <li>{@code --public-host <ip-or-dns>} / {@code P2PCHAT_RELAY_PUBLIC_HOST} (external IP/domain when behind NAT/Docker)
 *   <li>{@code --public-port <n>} / {@code P2PCHAT_RELAY_PUBLIC_PORT} (external TCP port if mapped differently)
 *   <li>{@code --announce-multiaddr <addr>} / {@code P2PCHAT_RELAY_ANNOUNCE_ADDR} (full multiaddr override)
 * </ul>
 */
public class RelayServerMain {

    public static final int DEFAULT_PORT = 9100;
    public static final List<String> RELAY_MIGRATION_SCRIPTS = List.of(
            "V001__relay_spool.sql",
            "V002__spool_ack.sql",
            "V003__spool_indexes.sql"
    );

    record RelayCliConfig(
            int port,
            Path dataDir,
            String publicHost,
            Integer publicPort,
            String announceMultiaddr,
            boolean helpRequested) {
    }

    public static void main(String[] args) throws Exception {
        RelayCliConfig cfg = parseArgs(args, System.getenv());
        if (cfg.helpRequested()) {
            printUsage();
            return;
        }

        Path baseDir = cfg.dataDir().toAbsolutePath().normalize();
        Files.createDirectories(baseDir);
        System.setProperty("p2pchat.logDir", baseDir.resolve("logs").toString());
        Logger log = LoggerFactory.getLogger(RelayServerMain.class);

        IdentityService identityService = new JavaIdentityService(baseDir);
        Identity identity = identityService.hasIdentity()
                ? identityService.loadIdentity()
                : identityService.createIdentity("relay");

        byte[] rawPublicKey = Ed25519RecordKeys.rawPublicKeyFromX509(identity.publicKey());
        String canonicalPeerId = Ed25519RecordKeys.peerIdFromRawPublicKey(rawPublicKey);

        MigrationRunner relayMigrations = new MigrationRunner("/db/relay-migration/", RELAY_MIGRATION_SCRIPTS);
        SqliteDatabase spoolDatabase = SqliteDatabase.openOrCreate(baseDir, "relay-spool.sqlite", relayMigrations);
        SqliteDatabase discoveryDatabase = SqliteDiscoveryRecordStore.openDatabase(baseDir);
        SqliteRelaySpool spool = new SqliteRelaySpool(spoolDatabase.connection());
        spool.purgeExpired(Instant.now()).thenAccept(purged -> {
            if (purged > 0) {
                log.info("startup sweep purged {} expired spooled message(s)", purged);
            }
        });
        spool.startPeriodicPurge(Duration.ofHours(1));

        RelayRegistry relayRegistry = new RelayRegistry(spool);
        DiscoveryRegistry discoveryRegistry = new DiscoveryRegistry(
                new SqliteDiscoveryRecordStore(discoveryDatabase));
        discoveryRegistry.startPeriodicEviction(Duration.ofMinutes(15));

        PeerNetworkService network = new Libp2pNetworkService();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("shutting down relay-server...");
            try {
                network.stop();
            } catch (Exception e) {
                log.warn("error while stopping relay network host", e);
            }
            discoveryRegistry.close();
            try {
                discoveryDatabase.close();
            } catch (SQLException e) {
                log.warn("failed to close discovery database", e);
            }
            spool.close();
            try {
                spoolDatabase.close();
            } catch (SQLException e) {
                log.warn("failed to close spool database", e);
            }
        }, "relay-shutdown"));

        network.start(cfg.port(), identityService.rawPrivateKeySeed(), (sender, data) -> { }, relayRegistry, discoveryRegistry);

        String dialableAddress = resolveAnnouncedMultiaddr(network.listenAddresses(), cfg, canonicalPeerId);

        log.info("==================================================================");
        log.info("P2P-Chat Relay & Discovery Server READY");
        log.info("Canonical Peer ID        : {}", canonicalPeerId);
        log.info("Data directory           : {}", baseDir);
        log.info("Listen TCP port          : {}", cfg.port());
        log.info("Dialable relay multiaddr : {}", dialableAddress);
        for (String addr : network.listenAddresses()) {
            log.info("Raw listen address       : {}", addr);
        }
        log.info("Connect clients with     : --relay {}", dialableAddress);
        log.info("==================================================================");

        Thread.currentThread().join();
    }

    static String resolveAnnouncedMultiaddr(String[] listenAddresses, RelayCliConfig cfg, String canonicalPeerId) {
        if (cfg.announceMultiaddr() != null && !cfg.announceMultiaddr().isBlank()) {
            String trimmed = cfg.announceMultiaddr().trim();
            return trimmed.contains("/p2p/") ? trimmed : trimmed + "/p2p/" + canonicalPeerId;
        }
        return DialableAddressResolver.resolveWithPublicOverride(
                listenAddresses, cfg.publicHost(), cfg.publicPort(), canonicalPeerId);
    }

    static RelayCliConfig parseArgs(String[] args, Map<String, String> env) {
        int port = envInt(env, "P2PCHAT_RELAY_PORT", DEFAULT_PORT);
        String defaultDirProp = System.getProperty("p2pchat.dataDir", ".p2p-chat-relay-data");
        String envDir = envStr(env, "P2PCHAT_RELAY_DATA_DIR");
        Path dataDir = envDir != null ? Path.of(envDir) : Path.of(System.getProperty("user.dir"), defaultDirProp);
        String publicHost = envStr(env, "P2PCHAT_RELAY_PUBLIC_HOST");
        Integer publicPort = env.containsKey("P2PCHAT_RELAY_PUBLIC_PORT") && !env.get("P2PCHAT_RELAY_PUBLIC_PORT").isBlank()
                ? Integer.parseInt(env.get("P2PCHAT_RELAY_PUBLIC_PORT").trim())
                : null;
        String announceAddr = envStr(env, "P2PCHAT_RELAY_ANNOUNCE_ADDR");
        boolean help = false;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> help = true;
                case "--port" -> port = Integer.parseInt(requireArgValue(args, ++i, "--port"));
                case "--data-dir" -> dataDir = Path.of(requireArgValue(args, ++i, "--data-dir"));
                case "--public-host" -> publicHost = requireArgValue(args, ++i, "--public-host");
                case "--public-port" -> publicPort = Integer.parseInt(requireArgValue(args, ++i, "--public-port"));
                case "--announce-multiaddr" -> announceAddr = requireArgValue(args, ++i, "--announce-multiaddr");
                default -> {
                    if (i == 0 && arg.matches("\\d+")) {
                        port = Integer.parseInt(arg);
                    } else {
                        throw new IllegalArgumentException("Unknown relay-server option: " + arg + " (use --help)");
                    }
                }
            }
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Relay port must be between 1 and 65535, got: " + port);
        }
        if (publicPort != null && (publicPort < 1 || publicPort > 65535)) {
            throw new IllegalArgumentException("Public port must be between 1 and 65535, got: " + publicPort);
        }
        return new RelayCliConfig(port, dataDir, publicHost, publicPort, announceAddr, help);
    }

    private static String requireArgValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static String envStr(Map<String, String> env, String key) {
        String val = env.get(key);
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private static int envInt(Map<String, String> env, String key, int fallback) {
        String val = envStr(env, key);
        return val == null ? fallback : Integer.parseInt(val);
    }

    private static void printUsage() {
        System.out.println("""
                Usage: relay-server [options]

                  --port <n>                    TCP listen port (default: 9100; env: P2PCHAT_RELAY_PORT)
                  --data-dir <dir>              Persistent identity & SQLite spool dir (env: P2PCHAT_RELAY_DATA_DIR)
                  --public-host <ip-or-dns>     External IPv4/IPv6 or DNS hostname to print in dialable multiaddr
                                                (env: P2PCHAT_RELAY_PUBLIC_HOST)
                  --public-port <n>             External TCP port if NAT/port-forwarded differently
                                                (env: P2PCHAT_RELAY_PUBLIC_PORT)
                  --announce-multiaddr <addr>   Explicit full multiaddr override (env: P2PCHAT_RELAY_ANNOUNCE_ADDR)
                  -h, --help                    Show this help
                """);
    }
}
