package com.p2pchat.network;

import com.p2pchat.model.PeerId;
import io.libp2p.core.Connection;
import io.libp2p.core.Host;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F-3a / F-3b regression suite: proves length-prefixed framing up to 2 MiB across Envelope,
 * Relay, and Discovery protocols, oversize frame rejection without OOM, and stream reclamation on
 * both initiator and responder ends.
 */
class TransportFramingAndStreamLeakStressTest {

    private Libp2pNetworkService senderService;
    private Libp2pNetworkService receiverService;

    @AfterEach
    void tearDown() throws Exception {
        if (senderService != null) {
            senderService.stop();
        }
        if (receiverService != null) {
            receiverService.stop();
        }
    }

    private static byte[] seed(int id) {
        byte[] s = new byte[32];
        s[0] = (byte) id;
        return s;
    }

    private Host extractHost(Libp2pNetworkService service) throws Exception {
        Field hostField = Libp2pNetworkService.class.getDeclaredField("host");
        hostField.setAccessible(true);
        return (Host) hostField.get(service);
    }

    private int totalOpenStreams(Libp2pNetworkService service, String sideLabel) throws Exception {
        Host host = extractHost(service);
        int total = 0;
        for (Connection conn : host.getNetwork().getConnections()) {
            var muxerSession = conn.muxerSession();
            Field streamMapField = null;
            Class<?> cur = muxerSession.getClass();
            while (cur != null && cur != Object.class && streamMapField == null) {
                for (Field f : cur.getDeclaredFields()) {
                    if (f.getName().equals("streamMap")) {
                        streamMapField = f;
                        break;
                    }
                }
                cur = cur.getSuperclass();
            }
            assertThat(streamMapField)
                    .as("Expected mplex MuxerSession.streamMap field on " + sideLabel + " (" + muxerSession.getClass().getName() + ")")
                    .isNotNull();
            streamMapField.setAccessible(true);
            Map<?, ?> map = (Map<?, ?>) streamMapField.get(muxerSession);
            total += map.size();
        }
        return total;
    }

    private void awaitZeroOpenStreams(Libp2pNetworkService service, String sideLabel) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        int open = totalOpenStreams(service, sideLabel);
        while (open > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
            open = totalOpenStreams(service, sideLabel);
        }
        assertThat(open).as(sideLabel + " should have zero leaked open streams").isZero();
    }

    @Test
    void testLargePayloadFramingSlicingOverMplex() throws Exception {
        List<byte[]> receivedChunks = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch receivedLatch = new CountDownLatch(1);

        receiverService = new Libp2pNetworkService();
        receiverService.start(0, seed(10), (sender, data) -> {
            receivedChunks.add(data);
            receivedLatch.countDown();
        });
        String receiverAddress = DialableAddressResolver.resolve(receiverService.listenAddresses());

        senderService = new Libp2pNetworkService();
        senderService.start(0, seed(11), (sender, data) -> { });

        int payloadSize = StreamFraming.MAX_FRAME_BYTES; // exact 2 MiB
        byte[] largePayload = new byte[payloadSize];
        Arrays.fill(largePayload, (byte) 0x42);

        senderService.sendEnvelope(receiverAddress, largePayload, 10000);

        assertThat(receivedLatch.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200);

        assertThat(receivedChunks).hasSize(1);
        assertThat(receivedChunks.get(0)).isEqualTo(largePayload);
    }

    @Test
    void envelopeBoundaryPayloadsArriveIntactAndOversizeIsRejected() throws Exception {
        int[] boundarySizes = new int[] {
                1,
                64 * 1024,
                (1024 * 1024) - 1,
                1024 * 1024,
                (1024 * 1024) + 1,
                StreamFraming.MAX_FRAME_BYTES
        };
        List<byte[]> received = new CopyOnWriteArrayList<>();
        CountDownLatch allArrived = new CountDownLatch(boundarySizes.length);

        receiverService = new Libp2pNetworkService();
        receiverService.start(0, seed(30), (sender, data) -> {
            received.add(data);
            allArrived.countDown();
        });
        String receiverAddress = DialableAddressResolver.resolve(receiverService.listenAddresses());

        senderService = new Libp2pNetworkService();
        senderService.start(0, seed(31), (sender, data) -> { });

        for (int size : boundarySizes) {
            byte[] payload = new byte[size];
            payload[0] = (byte) (size & 0xFF);
            payload[size - 1] = (byte) ((size >>> 8) & 0xFF);
            senderService.sendEnvelope(receiverAddress, payload, 10000);
        }

        assertThat(allArrived.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(received).hasSize(boundarySizes.length);
        for (int i = 0; i < boundarySizes.length; i++) {
            assertThat(received.get(i)).hasSize(boundarySizes[i]);
        }

        byte[] oversized = new byte[StreamFraming.MAX_FRAME_BYTES + 1];
        assertThatThrownBy(() -> senderService.sendEnvelope(receiverAddress, oversized, 5000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MAX_FRAME_BYTES");
    }

    @Test
    void relayAndDiscoveryProtocolsHandleLargeFramedPayloads() throws Exception {
        int largeSize = (1024 * 1024) + 4096; // > 1 MiB mplex slice boundary
        byte[] largeBody = new byte[largeSize];
        Arrays.fill(largeBody, (byte) 0x5A);

        CountDownLatch relayConnected = new CountDownLatch(1);
        CountDownLatch relayReceived = new CountDownLatch(1);
        AtomicReference<byte[]> relayPayload = new AtomicReference<>();
        AtomicReference<byte[]> publishedRecord = new AtomicReference<>();
        CountDownLatch discoveryPublished = new CountDownLatch(1);

        receiverService = new Libp2pNetworkService();
        receiverService.start(0, seed(40), (sender, data) -> { }, new RelayEventHandler() {
            @Override
            public void onConnected(PeerId peerId, RelayController controller) {
                relayConnected.countDown();
            }

            @Override
            public void onFrame(PeerId sender, RelayFrame frame) {
                relayPayload.set(frame.payload());
                relayReceived.countDown();
            }

            @Override
            public void onDisconnected(PeerId peerId, RelayController controller) {
            }
        }, new DiscoveryRequestHandler() {
            @Override
            public void onPublish(PeerId publisher, byte[] payload) {
                publishedRecord.set(payload);
                discoveryPublished.countDown();
            }

            @Override
            public byte[] onLookup(String targetPeerId) {
                return publishedRecord.get();
            }
        });
        String serverAddr = DialableAddressResolver.resolve(receiverService.listenAddresses());

        senderService = new Libp2pNetworkService();
        senderService.start(0, seed(41), (sender, data) -> { });

        RelayController relay = senderService.connectToRelay(serverAddr, new RelayEventHandler() {
            @Override
            public void onConnected(PeerId peerId, RelayController controller) {
            }

            @Override
            public void onFrame(PeerId sender, RelayFrame frame) {
            }

            @Override
            public void onDisconnected(PeerId peerId, RelayController controller) {
            }
        });
        try {
            assertThat(relayConnected.await(5, TimeUnit.SECONDS)).isTrue();
            relay.send(new RelayFrame(RelayFrameType.FORWARD, "peer-target", largeBody));
            assertThat(relayReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(relayPayload.get()).isEqualTo(largeBody);
        } finally {
            relay.close();
        }

        DiscoveryController discovery = senderService.connectToDiscovery(serverAddr);
        try {
            discovery.publish(largeBody);
            assertThat(discoveryPublished.await(5, TimeUnit.SECONDS)).isTrue();
            DiscoveryLookupResult found = discovery.lookup("any-peer").get(5, TimeUnit.SECONDS);
            assertThat(found.found()).isTrue();
            assertThat(found.payload()).isEqualTo(largeBody);
        } finally {
            discovery.close();
        }

        awaitZeroOpenStreams(senderService, "sender");
        awaitZeroOpenStreams(receiverService, "receiver");
    }

    @Test
    void testDirectSendEnvelopeClosesStreamsAtBothEndsWithoutLeaking() throws Exception {
        AtomicInteger receiveCount = new AtomicInteger(0);
        receiverService = new Libp2pNetworkService();
        receiverService.start(0, seed(20), (sender, data) -> receiveCount.incrementAndGet());
        String receiverAddress = DialableAddressResolver.resolve(receiverService.listenAddresses());

        senderService = new Libp2pNetworkService();
        senderService.start(0, seed(21), (sender, data) -> { });

        int sendCount = 100;
        for (int i = 0; i < sendCount; i++) {
            senderService.sendEnvelope(receiverAddress, ("msg " + i).getBytes(), 5000);
        }

        long deadline = System.currentTimeMillis() + 5_000;
        while (receiveCount.get() < sendCount && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(receiveCount.get()).isEqualTo(sendCount);

        awaitZeroOpenStreams(senderService, "sender");
        awaitZeroOpenStreams(receiverService, "receiver");
    }
}
