package com.p2pchat.network;

import io.libp2p.core.multiformats.Multiaddr;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DnsMultiaddrResolutionTest {

    private static final String SAMPLE_PEER_ID = "12D3KooWSNmripKgTnJbJbHRczoBsnky5TgC4Uq3iSKBsyC6moMb";

    @Test
    void leavesIpMultiaddrUnchanged() throws Exception {
        String ipAddr = "/ip4/203.0.113.10/tcp/9100/p2p/" + SAMPLE_PEER_ID;
        assertThat(Libp2pNetworkService.resolveDnsMultiaddr(ipAddr)).isEqualTo(ipAddr);
    }

    @Test
    void resolvesDns4LocalhostToValidIpv4Multiaddr() throws Exception {
        String dnsAddr = "/dns4/localhost/tcp/9100/p2p/" + SAMPLE_PEER_ID;
        String resolved = Libp2pNetworkService.resolveDnsMultiaddr(dnsAddr);
        String expected = "/ip4/127.0.0.1/tcp/9100/p2p/" + SAMPLE_PEER_ID;

        assertThat(resolved).isEqualTo(expected);
        Multiaddr parsed = Multiaddr.fromString(resolved);
        assertThat(parsed.getPeerId().toString()).isEqualTo(SAMPLE_PEER_ID);
    }
}
