package com.p2pchat.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MultiaddrPeerIdsTest {

    @Test
    void extractsTerminalAndRelayPeerIdsCorrectlyIncludingCircuitAddresses() {
        String relayAddr = "/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWRelayPeerId";
        String circuitAddr = "/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWRelayPeerId/p2p-circuit/p2p/12D3KooWTargetPeerId";
        String otherRelayAddr = "/ip4/198.51.100.20/tcp/9100/p2p/12D3KooWOtherRelayId";

        assertThat(MultiaddrPeerIds.extractPeerIdOrNull(relayAddr)).isEqualTo("12D3KooWRelayPeerId");
        assertThat(MultiaddrPeerIds.extractPeerIdOrNull(circuitAddr)).isEqualTo("12D3KooWTargetPeerId");
        assertThat(MultiaddrPeerIds.extractRelayPeerIdOrNull(circuitAddr)).isEqualTo("12D3KooWRelayPeerId");

        assertThat(MultiaddrPeerIds.isDistinctRelayPeer(relayAddr, circuitAddr)).isFalse();
        assertThat(MultiaddrPeerIds.isDistinctRelayPeer(relayAddr, otherRelayAddr)).isTrue();
        assertThat(MultiaddrPeerIds.extractPeerIdOrNull(null)).isNull();
        assertThat(MultiaddrPeerIds.extractPeerIdOrNull("/ip4/127.0.0.1/tcp/9100")).isNull();
    }
}
