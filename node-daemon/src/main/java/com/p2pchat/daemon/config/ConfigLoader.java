package com.p2pchat.daemon.config;

import com.p2pchat.daemon.json.JsonArray;
import com.p2pchat.daemon.json.JsonCodec;
import com.p2pchat.daemon.json.JsonNull;
import com.p2pchat.daemon.json.JsonNumber;
import com.p2pchat.daemon.json.JsonObject;
import com.p2pchat.daemon.json.JsonString;
import com.p2pchat.daemon.json.JsonValue;
import com.p2pchat.identity.JavaIdentityService;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * pre-m6h-hardening-plan.md, A-4a: loads and validates the daemon's configuration.
 *
 * <p><b>Precedence, highest first:</b> command-line flag, then environment variable
 * ({@code P2PCHAT_CONFIG}, {@code P2PCHAT_DATA_DIR}), then the config file, then the built-in
 * default. The daemon never rewrites an existing file; on the very first run, with no explicit
 * {@code --config}, it writes {@link #DEFAULT_CONFIG_TEXT} to {@code <dataDir>/config.json} once.
 *
 * <p><b>Where the file lives.</b> {@code --config} / {@code P2PCHAT_CONFIG} name it directly (and
 * it must exist). Otherwise it is {@code <dataDir>/config.json}, where {@code dataDir} here means
 * the {@code --data-dir} flag, else {@code P2PCHAT_DATA_DIR}, else {@code ~/.p2p-chat}. The file's
 * own {@code dataDir} key can redirect everything else to another directory, but only when neither
 * the flag nor the variable was given. Relative paths inside the file are resolved against the
 * file's own directory; a leading {@code ~/} means the user's home directory.
 *
 * <p><b>Validation</b> happens entirely here, at load time, and every {@link ConfigException}
 * names the offending key or flag. Unknown keys are ignored with a warning (ADR-0001, category 2);
 * a {@code configVersion} newer than {@link DaemonConfig#CURRENT_CONFIG_VERSION} is refused
 * (category 3). No relays is <i>not</i> an error: the daemon runs direct-only.
 *
 * <p>This class is a pure function of its arguments plus the file system: the environment and the
 * home directory are parameters, so tests never touch the real ones.
 */
public final class ConfigLoader {

    public static final String ENV_CONFIG = "P2PCHAT_CONFIG";
    public static final String ENV_DATA_DIR = "P2PCHAT_DATA_DIR";
    public static final String ENV_RELAY = "P2PCHAT_RELAY";
    public static final String ENV_VAULT_PASSPHRASE = "P2PCHAT_VAULT_PASSPHRASE";
    public static final String CONFIG_FILE_NAME = "config.json";
    public static final String DEFAULT_DATA_DIR_NAME = ".p2p-chat";
    public static final String DEFAULT_TOKEN_FILE_NAME = "rpc-token";

    /** What is written on first run. {@code null} always means "derive the default". */
    public static final String DEFAULT_CONFIG_TEXT = """
            {
              "configVersion": 1,
              "dataDir": null,
              "identity": { "displayName": null },
              "network": { "listenPort": 9300, "failoverAfterSeconds": 180 },
              "relays": [],
              "rpc": { "port": 9400, "tokenFile": null, "allowedOrigins": [] },
              "files": { "maxAcceptedFileSizeBytes": 2147483648 },
              "discovery": { "recordTtlHours": 168, "refreshHours": 6 }
            }
            """;

    /**
     * @param config             the resolved configuration
     * @param configFile         the file it was read from (or just created at)
     * @param warnings           non-fatal problems, already formatted for printing
     * @param createdDefaultFile whether this call wrote a fresh default file
     * @param vaultPassphrase    optional passphrase supplied via {@code --vault-passphrase} or
     *                           {@link #ENV_VAULT_PASSPHRASE} (kept off {@link DaemonConfig} so
     *                           {@code DaemonConfig.toString()} never contains secrets)
     */
    public record Loaded(
            DaemonConfig config,
            Path configFile,
            List<String> warnings,
            boolean createdDefaultFile,
            String vaultPassphrase) {

        public Loaded(DaemonConfig config, Path configFile, List<String> warnings, boolean createdDefaultFile) {
            this(config, configFile, warnings, createdDefaultFile, null);
        }
    }

    private ConfigLoader() {
    }

    public static Loaded load(String[] args, Map<String, String> env, Path userHome) throws ConfigException {
        Cli cli = parseArgs(args, userHome);

        Path explicitDataDir = cli.dataDir();
        if (explicitDataDir == null && notBlank(env.get(ENV_DATA_DIR))) {
            explicitDataDir = toAbsolute(env.get(ENV_DATA_DIR), userHome, ENV_DATA_DIR);
        }
        Path defaultDataDir = userHome.resolve(DEFAULT_DATA_DIR_NAME).toAbsolutePath().normalize();
        Path lookupDir = explicitDataDir != null ? explicitDataDir : defaultDataDir;

        Path configFile = cli.config();
        boolean explicitConfig = configFile != null;
        if (configFile == null && notBlank(env.get(ENV_CONFIG))) {
            configFile = toAbsolute(env.get(ENV_CONFIG), userHome, ENV_CONFIG);
            explicitConfig = true;
        }
        if (configFile == null) {
            configFile = lookupDir.resolve(CONFIG_FILE_NAME);
        }

        String text;
        boolean created = false;
        if (Files.isRegularFile(configFile)) {
            try {
                text = Files.readString(configFile, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new ConfigException("cannot read config file " + configFile + ": " + e.getMessage(), e);
            }
        } else if (explicitConfig) {
            throw new ConfigException("config file not found: " + configFile
                    + " (named by --config or " + ENV_CONFIG + ")");
        } else {
            writeDefaultFile(configFile);
            text = DEFAULT_CONFIG_TEXT;
            created = true;
        }

        List<String> warnings = new ArrayList<>();
        FileValues file = parseFile(text, configFile, userHome, warnings);

        Path dataDir = explicitDataDir != null ? explicitDataDir
                : file.dataDir() != null ? file.dataDir() : defaultDataDir;
        int listenPort = cli.listenPort() != null ? cli.listenPort() : file.listenPort();
        int rpcPort = cli.rpcPort() != null ? cli.rpcPort() : file.rpcPort();
        List<String> relays = file.relays();
        if (!cli.relays().isEmpty()) {
            relays = new ArrayList<>();
            for (String relay : cli.relays()) {
                relays.add(validateRelay(relay, "--relay"));
            }
        } else if (notBlank(env.get(ENV_RELAY))) {
            String rawEnvRelay = env.get(ENV_RELAY).trim();
            if (rawEnvRelay.equalsIgnoreCase("none") || rawEnvRelay.equalsIgnoreCase("direct")) {
                relays = List.of();
            } else {
                relays = new ArrayList<>();
                for (String entry : rawEnvRelay.split(",")) {
                    if (notBlank(entry)) {
                        relays.add(validateRelay(entry, ENV_RELAY));
                    }
                }
            }
        }
        Path tokenFile = file.tokenFile() != null ? file.tokenFile() : dataDir.resolve(DEFAULT_TOKEN_FILE_NAME);

        DaemonConfig config = new DaemonConfig(
                file.configVersion(), dataDir, file.displayName(), listenPort, relays, rpcPort, tokenFile,
                file.allowedOrigins(), file.maxAcceptedFileSizeBytes(), file.recordTtlHours(), file.refreshHours(),
                file.failoverAfterSeconds());
        String vaultPassphrase = cli.vaultPassphrase() != null
                ? cli.vaultPassphrase()
                : (notBlank(env.get(ENV_VAULT_PASSPHRASE)) ? env.get(ENV_VAULT_PASSPHRASE) : null);
        return new Loaded(config, configFile, List.copyOf(warnings), created, vaultPassphrase);
    }

    // ---------------------------------------------------------------------------------------
    // Command line
    // ---------------------------------------------------------------------------------------

    private record Cli(
            Path config,
            Path dataDir,
            Integer listenPort,
            Integer rpcPort,
            List<String> relays,
            String vaultPassphrase) {
    }

    private static Cli parseArgs(String[] args, Path userHome) throws ConfigException {
        Path config = null;
        Path dataDir = null;
        Integer listenPort = null;
        Integer rpcPort = null;
        List<String> relays = new ArrayList<>();
        String vaultPassphrase = null;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String flag = arg;
            String inlineValue = null;
            int equals = arg.indexOf('=');
            if (arg.startsWith("--") && equals > 0) {
                flag = arg.substring(0, equals);
                inlineValue = arg.substring(equals + 1);
            }
            switch (flag) {
                case "--config", "--data-dir", "--listen-port", "--rpc-port", "--relay", "--vault-passphrase" -> {
                    String value = inlineValue;
                    if (value == null) {
                        if (i + 1 >= args.length) {
                            throw new ConfigException(flag + " requires a value");
                        }
                        value = args[++i];
                    }
                    switch (flag) {
                        case "--config" -> config = toAbsolute(value, userHome, flag);
                        case "--data-dir" -> dataDir = toAbsolute(value, userHome, flag);
                        case "--listen-port" -> listenPort = parsePort(value, flag);
                        case "--rpc-port" -> rpcPort = parsePort(value, flag);
                        case "--vault-passphrase" -> vaultPassphrase = value;
                        default -> relays.add(value);
                    }
                }
                default -> throw new ConfigException("unknown option: " + arg + " (try --help)");
            }
        }
        return new Cli(config, dataDir, listenPort, rpcPort, relays, vaultPassphrase);
    }

    private static int parsePort(String value, String what) throws ConfigException {
        try {
            int port = Integer.parseInt(value.trim());
            if (port < 1 || port > 65535) {
                throw new NumberFormatException();
            }
            return port;
        } catch (NumberFormatException e) {
            throw new ConfigException(what + " must be a port number between 1 and 65535 (got '" + value + "')");
        }
    }

    // ---------------------------------------------------------------------------------------
    // File
    // ---------------------------------------------------------------------------------------

    private record FileValues(
            int configVersion, Path dataDir, String displayName, int listenPort, List<String> relays,
            int rpcPort, Path tokenFile, Set<String> allowedOrigins, long maxAcceptedFileSizeBytes,
            int recordTtlHours, int refreshHours, int failoverAfterSeconds) {
    }

    private static FileValues parseFile(String text, Path configFile, Path userHome, List<String> warnings)
            throws ConfigException {
        JsonValue parsed;
        try {
            parsed = JsonCodec.parse(text);
        } catch (IllegalArgumentException e) {
            throw new ConfigException("config file " + configFile + " is not valid JSON: " + e.getMessage(), e);
        }
        if (!(parsed instanceof JsonObject root)) {
            throw new ConfigException("config file " + configFile + " must contain a JSON object at the top level");
        }
        Path baseDir = configFile.toAbsolutePath().getParent();

        Section top = new Section(root, "", warnings);

        Integer version = top.optInt("configVersion", 1, Integer.MAX_VALUE);
        if (version == null) {
            throw new ConfigException("configVersion is required in " + configFile + " (current version is "
                    + DaemonConfig.CURRENT_CONFIG_VERSION + ")");
        }
        if (version > DaemonConfig.CURRENT_CONFIG_VERSION) {
            throw new ConfigException("configVersion " + version + " in " + configFile
                    + " is newer than this build supports (maximum " + DaemonConfig.CURRENT_CONFIG_VERSION
                    + "); upgrade the daemon or correct the file");
        }

        String dataDirText = top.optString("dataDir");
        Path dataDir = dataDirText == null ? null : resolveIn(dataDirText, baseDir, userHome, "dataDir");

        Section identity = top.section("identity");
        String displayName = identity.optString("displayName");
        if (displayName == null) {
            displayName = DaemonConfig.DEFAULT_DISPLAY_NAME;
        } else {
            validateDisplayName(displayName);
        }
        identity.warnUnknown();

        Section network = top.section("network");
        Integer listenPort = network.optInt("listenPort", 1, 65535);
        Integer failoverAfterSeconds = network.optInt("failoverAfterSeconds", 1, 86_400);
        network.warnUnknown();

        List<String> relays = new ArrayList<>();
        JsonArray relayArray = top.optArray("relays");
        if (relayArray != null) {
            for (int i = 0; i < relayArray.size(); i++) {
                String where = "relays[" + i + "]";
                if (!(relayArray.get(i) instanceof JsonObject entry)) {
                    throw new ConfigException(where + " must be an object like {\"multiaddr\": \"/ip4/.../p2p/...\"}");
                }
                Section relaySection = new Section(entry, where, warnings);
                String multiaddr = relaySection.optString("multiaddr");
                if (multiaddr == null) {
                    throw new ConfigException(where + ".multiaddr is required");
                }
                relays.add(validateRelay(multiaddr, where + ".multiaddr"));
                relaySection.warnUnknown();
            }
        }

        Section rpc = top.section("rpc");
        Integer rpcPort = rpc.optInt("port", 1, 65535);
        String tokenFileText = rpc.optString("tokenFile");
        Path tokenFile = tokenFileText == null ? null : resolveIn(tokenFileText, baseDir, userHome, "rpc.tokenFile");
        Set<String> origins = new LinkedHashSet<>();
        JsonArray originArray = rpc.optArray("allowedOrigins");
        if (originArray != null) {
            for (int i = 0; i < originArray.size(); i++) {
                if (!(originArray.get(i) instanceof JsonString origin)) {
                    throw new ConfigException("rpc.allowedOrigins[" + i + "] must be a string");
                }
                validateOrigin(origin.value(), "rpc.allowedOrigins[" + i + "]");
                origins.add(origin.value());
            }
        }
        rpc.warnUnknown();

        Section files = top.section("files");
        Long maxFileSize = files.optLong("maxAcceptedFileSizeBytes", 1, Long.MAX_VALUE);
        files.warnUnknown();

        Section discovery = top.section("discovery");
        Integer ttlHours = discovery.optInt("recordTtlHours", 1, 24 * 365);
        Integer refreshHours = discovery.optInt("refreshHours", 1, 24 * 365);
        discovery.warnUnknown();

        top.warnUnknown();

        int ttl = ttlHours != null ? ttlHours : DaemonConfig.DEFAULT_RECORD_TTL_HOURS;
        int refresh = refreshHours != null ? refreshHours : DaemonConfig.DEFAULT_REFRESH_HOURS;
        if (refresh >= ttl) {
            throw new ConfigException("discovery.refreshHours (" + refresh
                    + ") must be less than discovery.recordTtlHours (" + ttl
                    + "), or the published record would expire before it is refreshed");
        }

        return new FileValues(
                version, dataDir, displayName,
                listenPort != null ? listenPort : DaemonConfig.DEFAULT_LISTEN_PORT,
                relays,
                rpcPort != null ? rpcPort : DaemonConfig.DEFAULT_RPC_PORT,
                tokenFile, origins,
                maxFileSize != null ? maxFileSize : DaemonConfig.DEFAULT_MAX_ACCEPTED_FILE_SIZE_BYTES,
                ttl, refresh,
                failoverAfterSeconds != null ? failoverAfterSeconds : DaemonConfig.DEFAULT_FAILOVER_AFTER_SECONDS);
    }

    /** A JSON object plus the bookkeeping needed to type-check keys and report unknown ones. */
    private static final class Section {
        private final JsonObject object;
        private final String name;
        private final List<String> warnings;
        private final Set<String> seen = new HashSet<>();

        Section(JsonObject object, String name, List<String> warnings) {
            this.object = object;
            this.name = name;
            this.warnings = warnings;
        }

        String path(String key) {
            return name.isEmpty() ? key : name + "." + key;
        }

        /** The raw value, or {@code null} if the key is absent or JSON {@code null}. */
        private JsonValue raw(String key) {
            seen.add(key);
            JsonValue value = object.get(key);
            return value == null || value instanceof JsonNull ? null : value;
        }

        Section section(String key) throws ConfigException {
            JsonValue value = raw(key);
            if (value == null) {
                return new Section(JsonObject.of(), path(key), warnings);
            }
            if (!(value instanceof JsonObject child)) {
                throw new ConfigException(path(key) + " must be an object");
            }
            return new Section(child, path(key), warnings);
        }

        String optString(String key) throws ConfigException {
            JsonValue value = raw(key);
            if (value == null) {
                return null;
            }
            if (!(value instanceof JsonString string)) {
                throw new ConfigException(path(key) + " must be a string or null");
            }
            return string.value();
        }

        JsonArray optArray(String key) throws ConfigException {
            JsonValue value = raw(key);
            if (value == null) {
                return null;
            }
            if (!(value instanceof JsonArray array)) {
                throw new ConfigException(path(key) + " must be an array");
            }
            return array;
        }

        Integer optInt(String key, long min, long max) throws ConfigException {
            Long value = optLong(key, min, max);
            return value == null ? null : Math.toIntExact(value);
        }

        Long optLong(String key, long min, long max) throws ConfigException {
            JsonValue value = raw(key);
            if (value == null) {
                return null;
            }
            if (!(value instanceof JsonNumber number)) {
                throw new ConfigException(path(key) + " must be an integer between " + min + " and " + max);
            }
            try {
                BigDecimal exact = number.asBigDecimal();
                long asLong = exact.longValueExact();
                if (asLong < min || asLong > max) {
                    throw new ArithmeticException();
                }
                return asLong;
            } catch (ArithmeticException e) {
                throw new ConfigException(path(key) + " must be an integer between " + min + " and " + max
                        + " (got " + number.raw() + ")");
            }
        }

        void warnUnknown() {
            for (String key : object.members().keySet()) {
                if (!seen.contains(key)) {
                    warnings.add("unknown config key '" + path(key) + "' ignored");
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Validators and helpers
    // ---------------------------------------------------------------------------------------

    /**
     * A relay address must name the relay's peer id: {@code RelaySession} otherwise only discovers
     * its absence long after startup. The peer id must be the final path component.
     */
    static String validateRelay(String multiaddr, String where) throws ConfigException {
        String trimmed = multiaddr.trim();
        int marker = trimmed.lastIndexOf("/p2p/");
        String peerId = marker < 0 ? "" : trimmed.substring(marker + "/p2p/".length());
        if (!trimmed.startsWith("/") || peerId.isEmpty() || peerId.contains("/")) {
            throw new ConfigException(where + " must be a multiaddr ending in /p2p/<relay-peer-id>, e.g. "
                    + "/ip4/203.0.113.7/tcp/9100/p2p/12D3Koo... (got '" + multiaddr + "')");
        }
        return trimmed;
    }

    /** Accepts {@code scheme://host[:port]} with no path, plus the literals {@code null} and {@code file://}. */
    static void validateOrigin(String origin, String where) throws ConfigException {
        if (origin.equals("null") || origin.equals("file://")) {
            return;
        }
        try {
            URI uri = new URI(origin);
            boolean ok = uri.getScheme() != null && uri.getHost() != null
                    && (uri.getRawPath() == null || uri.getRawPath().isEmpty())
                    && uri.getRawQuery() == null && uri.getRawFragment() == null && uri.getRawUserInfo() == null;
            if (ok) {
                return;
            }
        } catch (URISyntaxException ignored) {
            // falls through to the error below
        }
        throw new ConfigException(where + " must look like http://localhost:5173 (scheme://host[:port], no path), "
                + "or the literal null or file:// (got '" + origin + "')");
    }

    private static void validateDisplayName(String displayName) throws ConfigException {
        if (displayName.isBlank()) {
            throw new ConfigException("identity.displayName must not be blank (use null for the default)");
        }
        if (displayName.codePointCount(0, displayName.length()) > JavaIdentityService.MAX_DISPLAY_NAME_LENGTH) {
            throw new ConfigException("identity.displayName is longer than "
                    + JavaIdentityService.MAX_DISPLAY_NAME_LENGTH + " characters");
        }
        boolean bad = displayName.codePoints().anyMatch(cp -> {
            int type = Character.getType(cp);
            return type == Character.CONTROL || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR;
        });
        if (bad) {
            throw new ConfigException("identity.displayName must not contain control or line-break characters");
        }
    }

    /** {@code ~} expansion, then absolute and normalized against the process working directory. */
    private static Path toAbsolute(String value, Path userHome, String what) throws ConfigException {
        try {
            return expandHome(value, userHome).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new ConfigException(what + " is not a valid path: " + value, e);
        }
    }

    /** Like {@link #toAbsolute} but a relative path resolves against {@code baseDir} (the config file's directory). */
    private static Path resolveIn(String value, Path baseDir, Path userHome, String what) throws ConfigException {
        try {
            Path expanded = expandHome(value, userHome);
            Path resolved = expanded.isAbsolute() ? expanded : baseDir.resolve(expanded);
            return resolved.toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new ConfigException(what + " is not a valid path: " + value, e);
        }
    }

    private static Path expandHome(String value, Path userHome) {
        if (value.equals("~")) {
            return userHome;
        }
        if (value.startsWith("~/") || value.startsWith("~\\")) {
            return userHome.resolve(value.substring(2));
        }
        return Path.of(value);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static void writeDefaultFile(Path configFile) throws ConfigException {
        try {
            Path parent = configFile.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            Path temporary = parent.resolve(configFile.getFileName() + ".tmp");
            try {
                Files.writeString(temporary, DEFAULT_CONFIG_TEXT, StandardCharsets.UTF_8);
                Files.move(temporary, configFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new ConfigException("cannot create default config file " + configFile + ": " + e.getMessage(), e);
        }
    }
}
