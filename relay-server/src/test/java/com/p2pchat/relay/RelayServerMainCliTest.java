package com.p2pchat.relay;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RelayServerMainCliTest {

    @Test
    void parsesFlagsEnvironmentAndPositionalPortAndResolvesPublicAnnounceMultiaddr() {
        var fromEnv = RelayServerMain.parseArgs(
                new String[0],
                Map.of(
                        "P2PCHAT_RELAY_PORT", "9200",
                        "P2PCHAT_RELAY_DATA_DIR", "/data/relay",
                        "P2PCHAT_RELAY_PUBLIC_HOST", "203.0.113.77",
                        "P2PCHAT_RELAY_PUBLIC_PORT", "443"));
        assertThat(fromEnv.port()).isEqualTo(9200);
        assertThat(fromEnv.dataDir()).isEqualTo(Path.of("/data/relay"));
        assertThat(fromEnv.publicHost()).isEqualTo("203.0.113.77");
        assertThat(fromEnv.publicPort()).isEqualTo(443);

        String announced = RelayServerMain.resolveAnnouncedMultiaddr(
                new String[]{"/ip4/0.0.0.0/tcp/9200/p2p/12D3KooWRelayId"},
                fromEnv,
                "12D3KooWRelayId");
        assertThat(announced).isEqualTo("/ip4/203.0.113.77/tcp/443/p2p/12D3KooWRelayId");

        var fromFlags = RelayServerMain.parseArgs(
                new String[]{"--port", "9500", "--public-host", "relay.p2pchat.org"},
                Map.of("P2PCHAT_RELAY_PORT", "9200"));
        assertThat(fromFlags.port()).isEqualTo(9500);
        assertThat(RelayServerMain.resolveAnnouncedMultiaddr(
                new String[]{"/ip4/0.0.0.0/tcp/9500/p2p/12D3KooWRelayId"},
                fromFlags,
                "12D3KooWRelayId")).isEqualTo("/dns4/relay.p2pchat.org/tcp/9500/p2p/12D3KooWRelayId");

        var legacyPositional = RelayServerMain.parseArgs(new String[]{"9111"}, Map.of());
        assertThat(legacyPositional.port()).isEqualTo(9111);

        assertThatThrownBy(() -> RelayServerMain.parseArgs(new String[]{"--unknown"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
