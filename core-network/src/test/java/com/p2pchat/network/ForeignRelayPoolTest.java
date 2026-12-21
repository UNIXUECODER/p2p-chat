package com.p2pchat.network;

import com.p2pchat.model.PeerId;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class ForeignRelayPoolTest {

    @Test
    void reusesPooledConnectionsRoutesStoredAcksEvictsLruAndClosesIdleStreams() throws Exception {
        AtomicLong clock = new AtomicLong(10_000L);
        AtomicInteger dialCount = new AtomicInteger();
        Map<String, FakeRelayStream> activeStreams = new ConcurrentHashMap<>();
        List<RelayFrame> storedAcks = new CopyOnWriteArrayList<>();

        PeerNetworkService fakeNetwork = new PeerNetworkService() {
            @Override
            public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage handler) {
            }

            @Override
            public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage handler,
                              RelayEventHandler relayHandler) {
            }

            @Override
            public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage envelopeHandler,
                              RelayEventHandler relayHandler, DiscoveryRequestHandler discoveryHandler) {
            }

            @Override
            public void stop() {
            }

            @Override
            public String[] listenAddresses() {
                return new String[0];
            }

            @Override
            public long pingPeer(String multiaddr) {
                return 0L;
            }

            @Override
            public void sendEnvelope(String targetMultiaddr, byte[] envelopeBytes) {
            }

            @Override
            public void sendEnvelope(String targetMultiaddr, byte[] envelopeBytes, long timeoutMillis) {
            }

            @Override
            public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler handler) {
                dialCount.incrementAndGet();
                FakeRelayStream stream = new FakeRelayStream(handler);
                activeStreams.put(relayMultiaddr, stream);
                return stream;
            }

            @Override
            public DiscoveryController connectToDiscovery(String discoveryMultiaddr) {
                throw new UnsupportedOperationException();
            }
        };

        try (ForeignRelayPool pool = new ForeignRelayPool(
                fakeNetwork, storedAcks::add, (c, f) -> { }, 2, Duration.ofSeconds(30), clock::get)) {
            String relayB = "/ip4/198.51.100.2/tcp/9100/p2p/12D3KooWRelayB";
            String relayC = "/ip4/198.51.100.3/tcp/9100/p2p/12D3KooWRelayC";
            String relayD = "/ip4/198.51.100.4/tcp/9100/p2p/12D3KooWRelayD";

            assertThat(pool.forward(relayB, "12D3KooWBob", new byte[]{1, 2}, 77L).get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(pool.forward(relayB, "12D3KooWBob", new byte[]{3, 4}, 78L).get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(dialCount).hasValue(1);
            assertThat(storedAcks).hasSize(2);
            assertThat(RelayFrame.trackingIdOfStored(storedAcks.get(0))).isEqualTo(77L);

            // Dial relayC and relayD -> maxRelays=2 evicts LRU relayB and closes its stream
            clock.addAndGet(1_000L);
            assertThat(pool.forward(relayC, "12D3KooWCarol", new byte[]{5}, 79L).get(5, TimeUnit.SECONDS)).isTrue();
            clock.addAndGet(1_000L);
            assertThat(pool.forward(relayD, "12D3KooWDave", new byte[]{6}, 80L).get(5, TimeUnit.SECONDS)).isTrue();

            assertThat(pool.activeConnectionCount()).isEqualTo(2);
            assertThat(activeStreams.get(relayB).closed).isTrue();

            // Advance past 30s idle timeout -> evictIdle closes relayC and relayD
            clock.addAndGet(35_000L);
            assertThat(pool.evictIdle()).isEqualTo(2);
            assertThat(pool.activeConnectionCount()).isZero();
            assertThat(activeStreams.get(relayC).closed).isTrue();
            assertThat(activeStreams.get(relayD).closed).isTrue();
        }
    }

    private static final class FakeRelayStream implements RelayController {
        final RelayEventHandler handler;
        final List<RelayFrame> sent = new ArrayList<>();
        volatile boolean closed;

        FakeRelayStream(RelayEventHandler handler) {
            this.handler = handler;
        }

        @Override
        public void send(RelayFrame frame) {
            if (closed) {
                throw new IllegalStateException("stream closed");
            }
            sent.add(frame);
            if (frame.type() == RelayFrameType.FORWARD && frame.spoolId() > 0) {
                handler.onFrame(PeerId.of("12D3KooWRelay"),
                        RelayFrame.stored(frame.peerId(), 1L, frame.spoolId()));
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
