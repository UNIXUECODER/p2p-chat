package com.p2pchat.daemon.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A-4a: precedence, first-run behaviour and every validation rule of {@link ConfigLoader}. */
class ConfigLoaderTest {

    private static final String RELAY = "/ip4/203.0.113.7/tcp/9100/p2p/12D3KooWRelayRelayRelayRelayRelayRelayRelayRelay1";
    private static final String RELAY_2 = "/ip4/203.0.113.8/tcp/9100/p2p/12D3KooWRelayRelayRelayRelayRelayRelayRelayRelay2";

    private Path home;

    @BeforeEach
    void setUp() throws IOException {
        home = Files.createTempDirectory("p2pchat-config-test").toRealPath();
    }

    @AfterEach
    void tearDown() throws IOException {
        try (Stream<Path> walk = Files.walk(home)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
    }

    private Path writeConfig(String name, String json) throws IOException {
        Path file = home.resolve(name);
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return file;
    }

    private ConfigLoader.Loaded load(Map<String, String> env, String... args) throws ConfigException {
        return ConfigLoader.load(args, env, home);
    }

    // --- first run ------------------------------------------------------------------------

    @Test
    void firstRunWritesDefaultFileAndReturnsDefaults() throws Exception {
        ConfigLoader.Loaded loaded = load(Map.of());

        Path expectedDataDir = home.resolve(".p2p-chat");
        assertThat(loaded.createdDefaultFile()).isTrue();
        assertThat(loaded.configFile()).isEqualTo(expectedDataDir.resolve("config.json"));
        assertThat(Files.readString(loaded.configFile())).isEqualTo(ConfigLoader.DEFAULT_CONFIG_TEXT);

        DaemonConfig config = loaded.config();
        assertThat(config.configVersion()).isEqualTo(1);
        assertThat(config.dataDir()).isEqualTo(expectedDataDir);
        assertThat(config.displayName()).isEqualTo("anonymous");
        assertThat(config.listenPort()).isEqualTo(9300);
        assertThat(config.rpcPort()).isEqualTo(9400);
        assertThat(config.relays()).isEmpty();
        assertThat(config.primaryRelay()).isNull();
        assertThat(config.tokenFile()).isEqualTo(expectedDataDir.resolve("rpc-token"));
        assertThat(config.allowedOrigins()).isEmpty();
        assertThat(config.maxAcceptedFileSizeBytes()).isEqualTo(2147483648L);
        assertThat(config.recordTtlHours()).isEqualTo(144);
        assertThat(config.refreshHours()).isEqualTo(6);
        assertThat(config.failoverAfterSeconds()).isEqualTo(180);
        assertThat(loaded.warnings()).isEmpty();
    }

    @Test
    void existingFileIsNeverRewritten() throws Exception {
        load(Map.of());
        Path file = home.resolve(".p2p-chat").resolve("config.json");
        String edited = ConfigLoader.DEFAULT_CONFIG_TEXT.replace("9300", "9555");
        Files.writeString(file, edited);

        ConfigLoader.Loaded second = load(Map.of());

        assertThat(second.createdDefaultFile()).isFalse();
        assertThat(second.config().listenPort()).isEqualTo(9555);
        assertThat(Files.readString(file)).isEqualTo(edited);
    }

    // --- precedence -----------------------------------------------------------------------

    @Test
    void cliFlagBeatsFileValue() throws Exception {
        Path file = writeConfig("c.json", """
                {"configVersion":1,"network":{"listenPort":9301},"rpc":{"port":9401},
                 "relays":[{"multiaddr":"%s"}]}""".formatted(RELAY));

        ConfigLoader.Loaded loaded = load(Map.of(), "--config", file.toString(),
                "--listen-port", "9701", "--rpc-port=9801", "--relay", RELAY_2);

        assertThat(loaded.config().listenPort()).isEqualTo(9701);
        assertThat(loaded.config().rpcPort()).isEqualTo(9801);
        assertThat(loaded.config().relays()).containsExactly(RELAY_2);
    }

    @Test
    void fileValueUsedWhenNoFlag() throws Exception {
        Path file = writeConfig("c.json", """
                {"configVersion":1,"network":{"listenPort":9301},"relays":[{"multiaddr":"%s"}]}""".formatted(RELAY));

        ConfigLoader.Loaded loaded = load(Map.of(), "--config", file.toString());

        assertThat(loaded.config().listenPort()).isEqualTo(9301);
        assertThat(loaded.config().primaryRelay()).isEqualTo(RELAY);
        assertThat(loaded.createdDefaultFile()).isFalse();
    }

    @Test
    void environmentDataDirBeatsDefaultAndFlagBeatsEnvironment() throws Exception {
        Path envDir = home.resolve("from-env");
        Path flagDir = home.resolve("from-flag");

        ConfigLoader.Loaded viaEnv = load(Map.of(ConfigLoader.ENV_DATA_DIR, envDir.toString()));
        assertThat(viaEnv.config().dataDir()).isEqualTo(envDir);
        assertThat(viaEnv.configFile()).isEqualTo(envDir.resolve("config.json"));

        ConfigLoader.Loaded viaFlag = load(Map.of(ConfigLoader.ENV_DATA_DIR, envDir.toString()),
                "--data-dir", flagDir.toString());
        assertThat(viaFlag.config().dataDir()).isEqualTo(flagDir);
    }

    @Test
    void environmentConfigPathIsUsed() throws Exception {
        Path file = writeConfig("env.json", "{\"configVersion\":1,\"rpc\":{\"port\":9444}}");

        ConfigLoader.Loaded loaded = load(Map.of(ConfigLoader.ENV_CONFIG, file.toString()));

        assertThat(loaded.config().rpcPort()).isEqualTo(9444);
    }

    @Test
    void fileDataDirRedirectsOnlyWhenNothingExplicit() throws Exception {
        Path redirected = home.resolve("elsewhere");
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"dataDir\":\"" + redirected.toString().replace("\\", "\\\\") + "\"}");

        ConfigLoader.Loaded viaFile = load(Map.of(), "--config", file.toString());
        assertThat(viaFile.config().dataDir()).isEqualTo(redirected);
        assertThat(viaFile.config().tokenFile()).isEqualTo(redirected.resolve("rpc-token"));

        Path flagDir = home.resolve("flag-wins");
        ConfigLoader.Loaded viaFlag = load(Map.of(), "--config", file.toString(), "--data-dir", flagDir.toString());
        assertThat(viaFlag.config().dataDir()).isEqualTo(flagDir);
    }

    @Test
    void relativeTokenFileResolvesAgainstConfigDirectory() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"rpc\":{\"tokenFile\":\"secrets/tok\"}}");

        ConfigLoader.Loaded loaded = load(Map.of(), "--config", file.toString());

        assertThat(loaded.config().tokenFile()).isEqualTo(home.resolve("secrets").resolve("tok"));
    }

    @Test
    void tildeExpandsToHome() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"rpc\":{\"tokenFile\":\"~/tok\"}}");

        ConfigLoader.Loaded loaded = load(Map.of(), "--config", file.toString());

        assertThat(loaded.config().tokenFile()).isEqualTo(home.resolve("tok"));
    }

    // --- tolerated input ------------------------------------------------------------------

    @Test
    void emptyRelayListIsNotAnError() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"relays\":[]}");

        ConfigLoader.Loaded loaded = load(Map.of(), "--config", file.toString());

        assertThat(loaded.config().relays()).isEmpty();
        assertThat(loaded.config().primaryRelay()).isNull();
    }

    @Test
    void unknownKeysAreIgnoredWithWarnings() throws Exception {
        Path file = writeConfig("c.json", """
                {"configVersion":1,"surprise":true,"network":{"listenPort":9301,"mystery":1},
                 "relays":[{"multiaddr":"%s","weight":3}]}""".formatted(RELAY));

        ConfigLoader.Loaded loaded = load(Map.of(), "--config", file.toString());

        assertThat(loaded.config().listenPort()).isEqualTo(9301);
        assertThat(loaded.warnings()).hasSize(3);
        assertThat(loaded.warnings()).contains("unknown config key 'surprise' ignored");
        assertThat(loaded.warnings()).contains("unknown config key 'network.mystery' ignored");
        assertThat(loaded.warnings()).contains("unknown config key 'relays[0].weight' ignored");
    }

    @Test
    void validOriginsAreAccepted() throws Exception {
        Path file = writeConfig("c.json", """
                {"configVersion":1,"rpc":{"allowedOrigins":["http://localhost:5173","null","file://"]}}""");

        ConfigLoader.Loaded loaded = load(Map.of(), "--config", file.toString());

        assertThat(loaded.config().allowedOrigins()).hasSize(3);
    }

    // --- rejected input: each message must name the key ------------------------------------

    @Test
    void explicitConfigThatDoesNotExistIsAnError() {
        Path missing = home.resolve("nope.json");

        assertThatThrownBy(() -> load(Map.of(), "--config", missing.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("config file not found")
                .hasMessageContaining("nope.json");
    }

    @Test
    void relayWithoutPeerIdIsRejectedNamingTheKey() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"relays\":[{\"multiaddr\":\"/ip4/1.2.3.4/tcp/9100\"}]}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("relays[0].multiaddr")
                .hasMessageContaining("/p2p/");
    }

    @Test
    void relayFlagWithoutPeerIdIsRejectedNamingTheFlag() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString(), "--relay", "/ip4/1.2.3.4/tcp/9100"))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("--relay");
    }

    @Test
    void newerConfigVersionIsRefused() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":2}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("configVersion 2")
                .hasMessageContaining("newer");
    }

    @Test
    void missingConfigVersionIsRejected() throws Exception {
        Path file = writeConfig("c.json", "{\"network\":{\"listenPort\":9301}}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("configVersion is required");
    }

    @Test
    void portOutOfRangeNamesTheKey() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"rpc\":{\"port\":70000}}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("rpc.port")
                .hasMessageContaining("70000");
    }

    @Test
    void wrongTypeNamesTheKey() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"network\":{\"listenPort\":\"9301\"}}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("network.listenPort");
    }

    @Test
    void fractionalPortIsRejected() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"network\":{\"listenPort\":9300.5}}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("network.listenPort");
    }

    @Test
    void badPortFlagIsRejectedNamingTheFlag() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString(), "--listen-port", "abc"))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("--listen-port");
    }

    @Test
    void malformedOriginIsRejected() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"rpc\":{\"allowedOrigins\":[\"localhost:5173/app\"]}}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("rpc.allowedOrigins[0]");
    }

    @Test
    void refreshNotLessThanTtlIsRejected() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"discovery\":{\"recordTtlHours\":6,\"refreshHours\":6}}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("discovery.refreshHours");
    }

    @Test
    void blankDisplayNameIsRejected() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"identity\":{\"displayName\":\"  \"}}");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("identity.displayName");
    }

    @Test
    void displayNameIsUsedWhenGiven() throws Exception {
        Path file = writeConfig("c.json", "{\"configVersion\":1,\"identity\":{\"displayName\":\"Alice\"}}");

        assertThat(load(Map.of(), "--config", file.toString()).config().displayName()).isEqualTo("Alice");
    }

    @Test
    void invalidJsonIsRejected() throws Exception {
        Path file = writeConfig("c.json", "{ not json");

        assertThatThrownBy(() -> load(Map.of(), "--config", file.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("not valid JSON");
    }

    @Test
    void unknownCommandLineOptionIsRejected() {
        assertThatThrownBy(() -> load(Map.of(), "--frobnicate"))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("--frobnicate");
    }

    @Test
    void flagMissingItsValueIsRejected() {
        assertThatThrownBy(() -> load(Map.of(), "--rpc-port"))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("--rpc-port requires a value");
    }

    @Test
    void failoverAfterSecondsIsValidatedAndConfigurable() throws Exception {
        Path valid = writeConfig("valid-failover.json",
                "{\"configVersion\":1,\"network\":{\"failoverAfterSeconds\":45}}");
        assertThat(load(Map.of(), "--config", valid.toString()).config().failoverAfterSeconds()).isEqualTo(45);

        Path invalid = writeConfig("invalid-failover.json",
                "{\"configVersion\":1,\"network\":{\"failoverAfterSeconds\":0}}");
        assertThatThrownBy(() -> load(Map.of(), "--config", invalid.toString()))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("network.failoverAfterSeconds");
    }

    @Test
    void environmentRelayOverridesConfigAndSupportsNone() throws Exception {
        Path file = writeConfig("env-relay.json", """
                {"configVersion":1,"relays":[{"multiaddr":"%s"}]}""".formatted(RELAY));

        ConfigLoader.Loaded viaEnv = load(Map.of(ConfigLoader.ENV_RELAY, RELAY_2), "--config", file.toString());
        assertThat(viaEnv.config().relays()).containsExactly(RELAY_2);

        ConfigLoader.Loaded viaNone = load(Map.of(ConfigLoader.ENV_RELAY, "none"), "--config", file.toString());
        assertThat(viaNone.config().relays()).isEmpty();
        assertThat(viaNone.config().primaryRelay()).isNull();

        ConfigLoader.Loaded flagWins = load(Map.of(ConfigLoader.ENV_RELAY, "none"),
                "--config", file.toString(), "--relay", RELAY);
        assertThat(flagWins.config().relays()).containsExactly(RELAY);
    }
}
