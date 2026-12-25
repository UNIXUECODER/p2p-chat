package com.p2pchat.daemon.config;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * pre-m6h-hardening-plan.md, A-4a: the fully resolved, validated configuration of one daemon run.
 * Built only by {@link ConfigLoader}, which applies the precedence rule (CLI flag > environment
 * variable > config file > built-in default) before anything here is constructed, so every field
 * is final, non-null where documented, and already range-checked.
 *
 * <p>Nothing here is a secret, so {@link #toString()} is safe to log.
 *
 * @param configVersion            schema version of the file this was read from
 * @param dataDir                  absolute directory holding identity, database, token, etc.
 * @param displayName              name used when this daemon creates its identity on first run
 * @param listenPort               TCP port of the libp2p listener
 * @param relays                   configured relay multiaddrs, in preference order; may be empty
 *                                 (direct-only mode). Every entry contains {@code /p2p/<peer-id>}
 * @param rpcPort                  loopback port of the JSON-RPC WebSocket server
 * @param tokenFile                absolute path the RPC auth token is written to at startup
 * @param allowedOrigins           WebSocket {@code Origin} header values accepted in addition to
 *                                 "no Origin header at all" (non-browser clients)
 * @param maxAcceptedFileSizeBytes largest incoming file this daemon will accept
 * @param recordTtlHours           lifetime of this node's published discovery record
 * @param refreshHours             how often the record is republished; always &lt; the TTL
 * @param failoverAfterSeconds     how long the active relay may stay continuously unreachable
 *                                 before failing over to another configured relay (A-4b)
 */
public record DaemonConfig(
        int configVersion,
        Path dataDir,
        String displayName,
        int listenPort,
        List<String> relays,
        int rpcPort,
        Path tokenFile,
        Set<String> allowedOrigins,
        long maxAcceptedFileSizeBytes,
        int recordTtlHours,
        int refreshHours,
        int failoverAfterSeconds) {

    /** The newest {@code configVersion} this build understands. */
    public static final int CURRENT_CONFIG_VERSION = 1;

    public static final int DEFAULT_LISTEN_PORT = 9300;
    public static final int DEFAULT_RPC_PORT = 9400;
    public static final String DEFAULT_DISPLAY_NAME = "anonymous";
    public static final long DEFAULT_MAX_ACCEPTED_FILE_SIZE_BYTES = 2L * 1024 * 1024 * 1024;
    public static final int DEFAULT_RECORD_TTL_HOURS = 144;
    public static final int DEFAULT_REFRESH_HOURS = 6;
    public static final int DEFAULT_FAILOVER_AFTER_SECONDS = 180;

    public DaemonConfig(
            int configVersion,
            Path dataDir,
            String displayName,
            int listenPort,
            List<String> relays,
            int rpcPort,
            Path tokenFile,
            Set<String> allowedOrigins,
            long maxAcceptedFileSizeBytes,
            int recordTtlHours,
            int refreshHours) {
        this(configVersion, dataDir, displayName, listenPort, relays, rpcPort, tokenFile, allowedOrigins,
                maxAcceptedFileSizeBytes, recordTtlHours, refreshHours, DEFAULT_FAILOVER_AFTER_SECONDS);
    }

    public DaemonConfig {
        relays = List.copyOf(relays);
        allowedOrigins = Set.copyOf(allowedOrigins);
    }

    /**
     * The relay this daemon connects to, or {@code null} for direct-only mode. v1 uses exactly one
     * relay (DR-2: single shared relay); entries after the first are reserved for failover (A-4b).
     */
    public String primaryRelay() {
        return relays.isEmpty() ? null : relays.get(0);
    }
}
