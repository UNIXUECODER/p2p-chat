package com.p2pchat.network;

import com.p2pchat.model.PeerId;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** F-10a / F-10c: direct-failure backoff, shorter probe timeouts, reset on success, and direct-only mismatch mode. */
class ConnectionStrategyPathMemoryTest {

    @Test
    void failedDirectTriggersBackoffAndShortProbeAndResetsOnSuccess() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicBoolean directShouldFail = new AtomicBoolean(true);
        List<Long> recordedTimeouts = new ArrayList<>();
        FakeRelayNetwork relayNet = new FakeRelayNetwork();

        PeerNetworkService net = new PeerNetworkService() {
            @Override
            public void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) throws Exception {
                recordedTimeouts.add(timeoutMillis);
                if (directShouldFail.get()) {
                    throw new IOException("connection timed out");
                }
            }

            @Override
            public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) throws Exception {
                return relayNet.connectToRelay(relayMultiaddr, onEvent);
            }

            @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) { }
            @Override public void stop() { }
            @Override public String[] listenAddresses() { return new String[0]; }
            @Override public long pingPeer(String multiaddr) { return 0; }
            @Override public void sendEnvelope(String multiaddr, byte[] data) { }
            @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler) { }
            @Override public DiscoveryController connectToDiscovery(String discoveryMultiaddr) { throw new UnsupportedOperationException(); }
            @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) { }
        };

        try (RelaySession relaySession = new RelaySession(net, "/ip4/127.0.0.1/tcp/9100/p2p/12D3KooWRelay")) {
            relaySession.connect();
            PeerPathTracker tracker = new PeerPathTracker(new long[]{30_000L, 120_000L, 600_000L}, 2_000L, 64, clock::get);
            ConnectionStrategy strategy = new ConnectionStrategy(net, 5_000L, () -> relaySession, tracker);

            String direct = "/ip4/192.168.1.99/tcp/9300/p2p/12D3KooWBob";
            String bob = "12D3KooWBob";

            // 1. First failure uses 5_000ms direct timeout, falls back to relay, enters 30s backoff.
            assertThat(strategy.send(direct, null, bob, new byte[]{1})).isEqualTo(ConnectivityStatus.RELAYED);
            assertThat(recordedTimeouts).containsExactly(5_000L);
            assertThat(tracker.statsFor(bob).lastOutcome()).isEqualTo(PeerPathTracker.PathOutcome.RELAYED);
            assertThat(tracker.statsFor(bob).consecutiveDirectFailures()).isEqualTo(1);

            // 2. Second send before 30s skips direct entirely (0 direct dial attempts).
            clock.addAndGet(10_000L);
            assertThat(strategy.send(direct, null, bob, new byte[]{2})).isEqualTo(ConnectivityStatus.RELAYED);
            assertThat(recordedTimeouts).hasSize(1);

            // 3. After 30s elapses, tries one probe with shorter 2_000ms timeout; failing moves to 2m (120s) backoff.
            clock.addAndGet(25_000L);
            assertThat(strategy.send(direct, null, bob, new byte[]{3})).isEqualTo(ConnectivityStatus.RELAYED);
            assertThat(recordedTimeouts).containsExactly(5_000L, 2_000L);
            assertThat(tracker.statsFor(bob).consecutiveDirectFailures()).isEqualTo(2);

            // 4. Advance 120s and restore direct reachability -> probe succeeds and resets failure count & timeout.
            clock.addAndGet(120_000L);
            directShouldFail.set(false);
            assertThat(strategy.send(direct, null, bob, new byte[]{4})).isEqualTo(ConnectivityStatus.DIRECT);
            assertThat(recordedTimeouts).containsExactly(5_000L, 2_000L, 2_000L);
            assertThat(tracker.statsFor(bob).consecutiveDirectFailures()).isZero();
            assertThat(tracker.statsFor(bob).lastOutcome()).isEqualTo(PeerPathTracker.PathOutcome.DIRECT);

            // 5. Next failure uses initial 5_000ms again because backoff reset.
            directShouldFail.set(true);
            assertThat(strategy.send(direct, null, bob, new byte[]{5})).isEqualTo(ConnectivityStatus.RELAYED);
            assertThat(recordedTimeouts).containsExactly(5_000L, 2_000L, 2_000L, 5_000L);

            // 6. Direct-only mode (F-10c relay mismatch) does not fall back to active relay.
            clock.addAndGet(60_000L);
            assertThat(strategy.sendDirectOnly(direct, bob, new byte[]{6})).isEqualTo(ConnectivityStatus.UNREACHABLE);
            assertThat(tracker.statsFor(bob).lastOutcome()).isEqualTo(PeerPathTracker.PathOutcome.UNREACHABLE);
        }
    }
}
