package com.p2pchat.daemon.session;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.p2pchat.model.PeerId;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-6 (pre-m6h-hardening-plan.md): the daemon used to dial an address taken from inside a peer's
 * message, so one message could make it open connections to any host and port. These are the
 * table-driven tests the plan's "done when" asks for.
 *
 * <p>The local subnets are fixed here (192.168.1.0/24, fd12:3456::/64 and 100.64.0.0/10 is
 * deliberately NOT attached unless a test says so), so nothing depends on the machine running the
 * tests.
 */
class DialPolicyTest {

    private static final String PEER = "12D3KooWPeerUnderTest";
    private final PeerId peer = PeerId.of(PEER);

    private static DialPolicy.LocalSubnets subnets(DialPolicy.Subnet... attached) {
        return () -> List.of(attached);
    }

    private static DialPolicy.Subnet subnet(String address, int prefix) throws Exception {
        return new DialPolicy.Subnet(InetAddress.getByName(address), prefix);
    }

    private DialPolicy strict() throws Exception {
        return DialPolicy.strict(subnets(subnet("192.168.1.20", 24), subnet("fd12:3456::5", 64)), false);
    }

    private static String tcp4(String ip) {
        return "/ip4/" + ip + "/tcp/9000/p2p/" + PEER;
    }

    private static String tcp6(String ip) {
        return "/ip6/" + ip + "/tcp/9000/p2p/" + PEER;
    }

    // ------------------------------------------------------------------ what must still work

    @Test
    void allowsAnAddressOnASubnetThisNodeIsAttachedTo() throws Exception {
        assertThat(strict().evaluate(peer, tcp4("192.168.1.50")).allowed()).isTrue();
        assertThat(strict().evaluate(peer, tcp6("fd12:3456::9")).allowed()).isTrue();
    }

    @Test
    void allowsAPublicAddress() throws Exception {
        // A peer with a public address is legitimate. Proving it is the peer is the /p2p/ check;
        // limiting how often one peer can trigger dials is the separate rate-limit item.
        assertThat(strict().evaluate(peer, tcp4("8.8.8.8")).allowed()).isTrue();
        assertThat(strict().evaluate(peer, tcp6("2001:4860:4860::8888")).allowed()).isTrue();
    }

    @Test
    void cgnatSpaceIsAllowedOnlyWhenAnInterfaceIsAttachedToIt() throws Exception {
        // 100.64.0.0/10 is what Tailscale-style overlays use: the same rule as RFC 1918.
        assertThat(strict().evaluate(peer, tcp4("100.64.3.4")).allowed()).isFalse();
        DialPolicy withOverlay = DialPolicy.strict(subnets(subnet("100.64.9.9", 10)), false);
        assertThat(withOverlay.evaluate(peer, tcp4("100.64.3.4")).allowed()).isTrue();
    }

    // ------------------------------------------------------------------ always blocked classes

    @Test
    void blocksLoopbackInEveryFormIncludingTheIpv4MappedIpv6Disguises() throws Exception {
        for (String ip : List.of("127.0.0.1", "127.1.2.3", "127.255.255.254")) {
            assertThat(strict().evaluate(peer, tcp4(ip)).allowed()).as(ip).isFalse();
        }
        // The disguises: IPv6 spellings of 127.0.0.1 that a naive string check would wave through.
        for (String ip : List.of("::1", "::ffff:127.0.0.1", "::ffff:7f00:1", "0:0:0:0:0:ffff:7f00:1")) {
            assertThat(strict().evaluate(peer, tcp6(ip)).allowed()).as(ip).isFalse();
        }
    }

    @Test
    void blocksIpv6FormsThatEmbedAnIpv4AddressThroughATranslationOrCompatibilityPrefix() throws Exception {
        // Java does not call these loopback/private, yet some stacks route them to the embedded IPv4
        // address: the deprecated IPv4-compatible ::/96, and the NAT64 well-known prefix, which a
        // gateway on the victim's own network could translate to an internal 10.x address.
        for (String ip : List.of("::127.0.0.1", "::7f00:1", "::192.168.1.50", "64:ff9b::7f00:1",
                "64:ff9b::a00:5", "64:ff9b::c0a8:132")) {
            assertThat(strict().evaluate(peer, tcp6(ip)).allowed()).as(ip).isFalse();
        }
    }

    @Test
    void blocksUnspecifiedLinkLocalMulticastAndReservedRanges() throws Exception {
        for (String ip : List.of("0.0.0.0", "0.1.2.3", "169.254.1.1", "169.254.169.254", "224.0.0.1",
                "239.255.255.250", "240.0.0.1", "255.255.255.255")) {
            assertThat(strict().evaluate(peer, tcp4(ip)).allowed()).as(ip).isFalse();
        }
        for (String ip : List.of("::", "fe80::1", "febf::1", "ff02::1", "ff0e::1")) {
            assertThat(strict().evaluate(peer, tcp6(ip)).allowed()).as(ip).isFalse();
        }
    }

    @Test
    void blocksPrivateAddressesOnSubnetsThisNodeIsNotAttachedTo() throws Exception {
        for (String ip : List.of("10.0.0.5", "10.255.255.1", "172.16.0.1", "172.31.255.1", "192.168.2.5",
                "192.168.0.1")) {
            assertThat(strict().evaluate(peer, tcp4(ip)).allowed()).as(ip).isFalse();
        }
        for (String ip : List.of("fc00::1", "fd00::1", "fd12:3457::1")) {
            assertThat(strict().evaluate(peer, tcp6(ip)).allowed()).as(ip).isFalse();
        }
    }

    // ------------------------------------------------------------------ who answers, and what form

    @Test
    void requiresThePeerComponentToEqualTheAuthenticatedSender() throws Exception {
        assertThat(strict().evaluate(peer, "/ip4/192.168.1.50/tcp/9000/p2p/12D3KooWSomeoneElse").allowed()).isFalse();
        assertThat(strict().evaluate(peer, "/ip4/192.168.1.50/tcp/9000").allowed()).isFalse();
    }

    @Test
    void refusesEveryDnsFormBecauseTheResolvedAddressWouldBypassTheFilter() throws Exception {
        for (String dns : List.of("/dns4/localhost/tcp/22/p2p/" + PEER, "/dns6/localhost/tcp/22/p2p/" + PEER,
                "/dns/localhost/tcp/22/p2p/" + PEER, "/dnsaddr/example.com/p2p/" + PEER)) {
            DialPolicy.Decision decision = strict().evaluate(peer, dns);
            assertThat(decision.allowed()).as(dns).isFalse();
            assertThat(decision.reason()).containsIgnoringCase("dns");
        }
    }

    @Test
    void refusesAnythingButPlainIpTcpAddresses() throws Exception {
        for (String odd : List.of(
                "/ip4/192.168.1.50/udp/9000/quic-v1/p2p/" + PEER,
                "/ip4/192.168.1.50/tcp/9000/ws/p2p/" + PEER,
                "/ip4/192.168.1.50/tcp/9000/p2p/" + PEER + "/p2p-circuit",
                "/ip4/192.168.1.50/tcp/9000/p2p/" + PEER + "/extra",
                "192.168.1.50:9000", "", "/", "/ip4", "http://192.168.1.50/")) {
            assertThat(strict().evaluate(peer, odd).allowed()).as(odd).isFalse();
        }
    }

    @Test
    void refusesNonCanonicalIpv4SpellingsThatADialerMightReadDifferently() throws Exception {
        // The policy and the dialer must agree on what an address MEANS. Anything that is not
        // plain dotted-decimal is refused rather than interpreted, so there is nothing to disagree about.
        for (String ip : List.of("127.1", "0x7f.0.0.1", "017700000001", "2130706433", "010.0.0.1",
                "192.168.1.050", "192.168.1.256", "192.168.1", "192.168.1.1.1", "1.2.3.-4")) {
            assertThat(strict().evaluate(peer, tcp4(ip)).allowed()).as(ip).isFalse();
        }
    }

    @Test
    void refusesIpv6ZoneIdsAndMalformedLiterals() throws Exception {
        for (String ip : List.of("fe80::1%eth0", "fd12:3456::5%1", "gggg::1", ":::", "1:2:3:4:5:6:7:8:9")) {
            assertThat(strict().evaluate(peer, tcp6(ip)).allowed()).as(ip).isFalse();
        }
    }

    @Test
    void refusesOutOfRangeAndMalformedPorts() throws Exception {
        for (String port : List.of("0", "65536", "99999", "-1", "22abc", "", "0x16", "٢٢")) {
            assertThat(strict().evaluate(peer, "/ip4/192.168.1.50/tcp/" + port + "/p2p/" + PEER).allowed())
                    .as("port '%s'", port).isFalse();
        }
        assertThat(strict().evaluate(peer, "/ip4/192.168.1.50/tcp/1/p2p/" + PEER).allowed()).isTrue();
        assertThat(strict().evaluate(peer, "/ip4/192.168.1.50/tcp/65535/p2p/" + PEER).allowed()).isTrue();
    }

    // ------------------------------------------------------------------ the escape hatch and the null object

    @Test
    void allowLoopbackPermitsOnlyLoopbackAndNothingElseBlockedBecomesAllowed() throws Exception {
        DialPolicy dev = DialPolicy.strict(subnets(subnet("192.168.1.20", 24)), true);

        assertThat(dev.evaluate(peer, tcp4("127.0.0.1")).allowed()).isTrue();
        assertThat(dev.evaluate(peer, tcp6("::1")).allowed()).isTrue();
        assertThat(dev.evaluate(peer, tcp6("::ffff:127.0.0.1")).allowed()).isTrue();
        assertThat(dev.evaluate(peer, tcp4("169.254.1.1")).allowed()).isFalse();
        assertThat(dev.evaluate(peer, tcp4("10.0.0.5")).allowed()).isFalse();
        assertThat(dev.evaluate(peer, "/dns4/localhost/tcp/22/p2p/" + PEER).allowed()).isFalse();
        assertThat(dev.evaluate(peer, "/ip4/127.0.0.1/tcp/22/p2p/12D3KooWSomeoneElse").allowed()).isFalse();
    }

    @Test
    void permitAllIsExplicitlyNamedAndPermitsEverything() {
        DialPolicy open = DialPolicy.permitAll();
        assertThat(open.evaluate(peer, "/ip4/127.0.0.1/tcp/22/p2p/12D3KooWAnyone").allowed()).isTrue();
        assertThat(open.evaluate(peer, "/dns4/localhost/tcp/22").allowed()).isTrue();
    }

    // ------------------------------------------------------------------ filter(): the call-site API

    @Test
    void filterReturnsTheAddressWhenAllowedAndNullSoTheSendFallsBackToRelayWhenNot() throws Exception {
        DialPolicy policy = strict();
        String good = tcp4("192.168.1.50");
        assertThat(policy.filter(peer, good, "test")).isEqualTo(good);
        assertThat(policy.filter(peer, tcp4("127.0.0.1"), "test")).isNull();
        assertThat(policy.filter(peer, null, "test")).isNull();   // nothing to dial, nothing to log
        assertThat(policy.filter(peer, "  ", "test")).isNull();
    }

    @Test
    void aBlockedAddressIsLoggedWithThePurposeAndASanitisedCopyOfTheAddress() throws Exception {
        Logger dialPolicyLogger = (Logger) LoggerFactory.getLogger(DialPolicy.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        dialPolicyLogger.addAppender(appender);
        try {
            strict().filter(peer, "/ip4/127.0.0.1/tcp/22/p2p/" + PEER + "\nFAKE LOG LINE \u001b[31m", "delivery receipt");
        } finally {
            dialPolicyLogger.detachAppender(appender);
            appender.stop();
        }
        assertThat(appender.list).hasSize(1);
        String logged = appender.list.get(0).getFormattedMessage();
        assertThat(logged).contains("delivery receipt").contains(PEER);
        // The address is attacker-controlled: it must not be able to forge extra log lines.
        assertThat(logged.lines().count()).isEqualTo(1);
        assertThat(logged).doesNotContain("\u001b");
    }

    @Test
    void anAddressContainingControlCharactersIsRefused() throws Exception {
        assertThat(strict().evaluate(peer, "/ip4/192.168.1.50/tcp/9000/p2p/" + PEER + "\n").allowed()).isFalse();
    }

    // ------------------------------------------------------------------ Subnet arithmetic

    @Test
    void subnetContainmentRespectsThePrefixLengthAndAddressFamily() throws Exception {
        DialPolicy.Subnet lan = subnet("192.168.1.20", 24);
        assertThat(lan.contains(InetAddress.getByName("192.168.1.255"))).isTrue();
        assertThat(lan.contains(InetAddress.getByName("192.168.2.1"))).isFalse();
        assertThat(lan.contains(InetAddress.getByName("fd12:3456::1"))).isFalse(); // other family

        DialPolicy.Subnet odd = subnet("10.1.2.3", 20); // not byte-aligned: 10.1.0.0 - 10.1.15.255
        assertThat(odd.contains(InetAddress.getByName("10.1.15.200"))).isTrue();
        assertThat(odd.contains(InetAddress.getByName("10.1.16.1"))).isFalse();

        assertThat(subnet("10.9.9.9", 0).contains(InetAddress.getByName("10.200.0.1"))).isTrue(); // /0 matches the family
    }

    @Test
    void rateLimitsPerPeerDialsWithoutCountingRefusedAddressesOrBlockingOtherPeers() throws Exception {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000L);
        DialPolicy policy = DialPolicy.strict(
                subnets(subnet("192.168.1.20", 24)), false, 2, java.time.Duration.ofSeconds(10), clock::get);
        String valid = tcp4("192.168.1.50");
        String refused = tcp4("127.0.0.1");

        // Refused addresses must not burn the peer's dial budget.
        for (int i = 0; i < 5; i++) {
            assertThat(policy.filter(peer, refused, "test")).isNull();
        }
        assertThat(policy.filter(peer, valid, "test")).isEqualTo(valid);
        assertThat(policy.filter(peer, valid, "test")).isEqualTo(valid);
        assertThat(policy.filter(peer, valid, "test")).isNull();

        // Another peer still has its own independent budget.
        PeerId other = PeerId.of("12D3KooWOtherPeer");
        assertThat(policy.filter(other, "/ip4/192.168.1.51/tcp/9000/p2p/" + other.value(), "test")).isNotNull();

        // Advancing past the window refills the budget.
        clock.addAndGet(10_001L);
        assertThat(policy.filter(peer, valid, "test")).isEqualTo(valid);
    }

    @Test
    void prefersVerifiedRouteOverMessageEmbeddedAddressAndFiltersRoutesWithoutRateLimit() throws Exception {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000L);
        DialPolicy policy = DialPolicy.strict(
                subnets(subnet("192.168.1.20", 24)), false, 1, java.time.Duration.ofSeconds(10), clock::get);
        String verified = tcp4("192.168.1.60");
        String embedded = tcp4("192.168.1.70");

        assertThat(policy.filterPreferred(peer, verified, embedded, "receipt")).isEqualTo(verified);

        clock.addAndGet(10_001L);
        assertThat(policy.filterPreferred(peer, tcp4("10.0.0.5"), embedded, "receipt")).isEqualTo(embedded);

        // F-10b filterRoute enforces unattached subnet blocking without being blocked by the inbound rate limit.
        assertThat(policy.filterRoute(peer, tcp4("10.0.0.5"), "outbound")).isNull();
        assertThat(policy.filterRoute(peer, verified, "outbound")).isEqualTo(verified);
        assertThat(policy.filterRoute(peer, verified, "outbound")).isEqualTo(verified);
    }
}
