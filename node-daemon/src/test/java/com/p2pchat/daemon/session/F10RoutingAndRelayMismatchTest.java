package com.p2pchat.daemon.session;

import com.p2pchat.daemon.contact.ContactAddResult;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.contact.InviteCode;
import com.p2pchat.daemon.contact.InviteCodeCodec;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.messaging.HlcTimestamp;
import com.p2pchat.messaging.HybridLogicalClock;
import com.p2pchat.messaging.wire.ChatMessageCodec;
import com.p2pchat.messaging.wire.ChatMessagePayload;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.OnEnvelopeMessage;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.network.RelayFrameType;
import com.p2pchat.network.RelaySession;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.PeerRoute;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies Step 2 hardening:
 * <ul>
 *   <li>F-6 remainder: verified {@code peer_routes} direct address is preferred over message-embedded address.
 *   <li>F-10b: unattached private subnets on stored {@code peer_routes} trigger zero direct dials.
 *   <li>F-10c: relay mismatch warns on {@code contacts.add} and yields {@code RELAY_MISMATCH} (with
 *       event) on send without pushing frames to a mismatched active relay.
 * </ul>
 */
class F10RoutingAndRelayMismatchTest {

    private static final String OWN_RELAY = "/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWOwnRelay1111111111111111111111111";
    private static final String OTHER_RELAY = "/ip4/203.0.113.20/tcp/9100/p2p/12D3KooWOtherRelay22222222222222222222222";

    @TempDir
    Path tempDir;

    private SqliteDatabase database;
    private SqliteStorageService storage;
    private PeerRoutingTable routingTable;
    private RecordingNetwork network;
    private SessionManager sessionManager;
    private RelaySession relaySession;

    private final PeerId ownPeerId = PeerId.of("12D3KooWOwnNode11111111111111111111111111111");
    private final PeerId bobPeerId = PeerId.of("12D3KooWBobPeer11111111111111111111111111111");

    @BeforeEach
    void setUp() throws Exception {
        database = SqliteDatabase.openOrCreate(tempDir);
        storage = new SqliteStorageService(database);
        routingTable = new PeerRoutingTable(storage);
        network = new RecordingNetwork();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sessionManager != null) {
            sessionManager.close();
        }
        if (relaySession != null) {
            relaySession.close();
        }
        database.close();
    }

    @Test
    void f10bSkipsUnattachedPrivateDiscoveryRouteWithoutAttemptingDirectDial() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        startSessionWithOwnRelay(events, lanStrictPolicy());

        String unattachedLanDirect = "/ip4/10.99.88.77/tcp/9300/p2p/" + bobPeerId.value();
        String conv = ConversationIds.direct(ownPeerId, bobPeerId);
        ChatSendResult chatResult = sessionManager.sendChatMessage(
                bobPeerId, unattachedLanDirect, OWN_RELAY, null, conv, "hello").get(3, TimeUnit.SECONDS);

        assertThat(chatResult.status()).isEqualTo(ConnectivityStatus.RELAYED);
        assertThat(network.directDialTargets).isEmpty();
        assertThat(network.relayedFrames).hasSize(1);

        Path sampleFile = Files.writeString(tempDir.resolve("doc.txt"), "payload");
        FileSendResult fileResult = sessionManager.sendFile(
                bobPeerId, unattachedLanDirect, OWN_RELAY, sampleFile).get(3, TimeUnit.SECONDS);
        assertThat(fileResult.status()).isEqualTo(ConnectivityStatus.RELAYED);
        assertThat(network.directDialTargets).isEmpty();
    }

    @Test
    void f6PrefersVerifiedPeerRouteDirectAddressOverMessageEmbeddedSenderAddress() throws Exception {
        startSessionWithOwnRelay(new CopyOnWriteArrayList<>(), lanStrictPolicy());
        sessionManager.setRouteLookup(routingTable::get);

        String verifiedDirect = "/ip4/192.168.1.55/tcp/9300/p2p/" + bobPeerId.value();
        String embeddedDirect = "/ip4/192.168.1.99/tcp/9300/p2p/" + bobPeerId.value();
        routingTable.upsert(new PeerRoute(bobPeerId, verifiedDirect, OWN_RELAY, "Bob", null, 100L));

        byte[] chatBytes = ChatMessageCodec.encode(new ChatMessagePayload(
                java.util.UUID.randomUUID().toString(), embeddedDirect,
                new HlcTimestamp(System.currentTimeMillis(), 0, bobPeerId.value()),
                ConversationIds.direct(ownPeerId, bobPeerId), "text/plain", "hi".getBytes(), null));
        sessionManager.handleDecryptedPlaintext(bobPeerId, chatBytes);

        // Auto-delivery receipt uses verified route address instead of message-embedded address!
        long deadline = System.currentTimeMillis() + 3_000L;
        while (network.directDialTargets.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        assertThat(network.directDialTargets).containsExactly(verifiedDirect);
    }

    @Test
    void f10cDetectsRelayMismatchAtContactsAddAndSendWithoutSendingToMismatchedRelay() throws Exception {
        // Part 1: contacts.add warns cleanly while persisting contact & route.
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(kp.getPublic().getEncoded());
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        byte[] seed = Arrays.copyOfRange(pkcs8, pkcs8.length - 32, pkcs8.length);
        PeerId peerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(rawPub));

        DiscoveryRecord foreignRecord = new DiscoveryRecord(
                List.of("/ip4/203.0.113.99/tcp/9300/p2p/" + peerId.value()),
                null, OTHER_RELAY, System.currentTimeMillis() + 60_000L, 1L, System.currentTimeMillis());
        byte[] signed = DiscoveryRecordCodec.encodeSigned(foreignRecord, rawPub, seed);

        ContactService contacts = new ContactService(
                (addr, target) -> CompletableFuture.completedFuture(new DiscoveryLookupResult(true, signed)),
                storage, routingTable, OWN_RELAY);
        String invite = InviteCodeCodec.encode(new InviteCode(peerId, OTHER_RELAY, "Foreign Bob"));

        ContactAddResult addResult = contacts.addContact(invite).get(3, TimeUnit.SECONDS);
        assertThat(addResult).isInstanceOf(ContactAddResult.Added.class);
        ContactAddResult.Added added = (ContactAddResult.Added) addResult;
        assertThat(added.warnings()).anySatisfy(w -> assertThat(w).contains("RELAY_MISMATCH"));
        assertThat(storage.getContact(peerId)).isNotNull();

        // Part 2: sendChatMessage and sendFile detect RELAY_MISMATCH when direct is unavailable
        // and refuse to push to our mismatched OWN_RELAY.
        List<String> events = new CopyOnWriteArrayList<>();
        startSessionWithOwnRelay(events, lanStrictPolicy());

        String conv = ConversationIds.direct(ownPeerId, bobPeerId);
        ChatSendResult mismatchChat = sessionManager.sendChatMessage(
                bobPeerId, null, OTHER_RELAY, null, conv, "across relays").get(3, TimeUnit.SECONDS);

        assertThat(mismatchChat.status()).isEqualTo(ConnectivityStatus.UNREACHABLE);
        assertThat(mismatchChat.failureReason()).isEqualTo("RELAY_MISMATCH");
        assertThat(network.relayedFrames).isEmpty();
        assertThat(storage.getMessage(mismatchChat.messageId()).state()).isEqualTo(DeliveryState.FAILED);
        long deadline = System.currentTimeMillis() + 3_000L;
        while (events.stream().noneMatch(e -> e.contains(mismatchChat.messageId() + ":FAILED:RELAY_MISMATCH"))
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        assertThat(events).anyMatch(e -> e.contains(mismatchChat.messageId() + ":FAILED:RELAY_MISMATCH"));

        Path sampleFile = Files.writeString(tempDir.resolve("offer.bin"), "abc");
        FileSendResult mismatchFile = sessionManager.sendFile(
                bobPeerId, null, OTHER_RELAY, sampleFile).get(3, TimeUnit.SECONDS);
        assertThat(mismatchFile.status()).isEqualTo(ConnectivityStatus.UNREACHABLE);
        assertThat(mismatchFile.failureReason()).isEqualTo("RELAY_MISMATCH");
        assertThat(network.relayedFrames).isEmpty();
    }

    private static DialPolicy lanStrictPolicy() throws Exception {
        var subnet = new DialPolicy.Subnet(InetAddress.getByName("192.168.1.20"), 24);
        return DialPolicy.strict(() -> List.of(subnet), false);
    }

    private void startSessionWithOwnRelay(List<String> failureEvents, DialPolicy policy) {
        DaemonEventListener listener = new DaemonEventListener() {
            @Override
            public void onDeliveryStateChanged(String messageId, DeliveryState newState, String failureReason) {
                failureEvents.add(messageId + ":" + newState + ":" + failureReason);
            }
        };
        sessionManager = new SessionManager(network, storage, null, new FileTransferHandler() {
        }, listener);
        sessionManager.initializeForTesting(
                ownPeerId, "/ip4/192.168.1.20/tcp/9300/p2p/" + ownPeerId.value(),
                new HybridLogicalClock(ownPeerId.value()), new FakeSecureSessionServiceForTest());
        relaySession = new RelaySession(network, OWN_RELAY);
        relaySession.connect();
        sessionManager.setRelaySessionForTesting(relaySession);
        sessionManager.setDialPolicyForTesting(policy);
    }

    @Test
    void defaultFileTransferHandlerPrefersVerifiedRouteAndFiltersChunkTargetRoutes() throws Exception {
        var policy = lanStrictPolicy();
        var handler = new DefaultFileTransferHandler(storage, DaemonEventListener.NONE);
        handler.setDialPolicy(policy);
        handler.setRouteLookup(routingTable::get);

        String verifiedDirect = "/ip4/192.168.1.77/tcp/9300/p2p/" + bobPeerId.value();
        String embeddedDirect = "/ip4/192.168.1.88/tcp/9300/p2p/" + bobPeerId.value();
        routingTable.upsert(new PeerRoute(bobPeerId, verifiedDirect, OWN_RELAY, "Bob", null, 100L));

        List<String> requestedTargets = new CopyOnWriteArrayList<>();
        handler.attach((peer, direct, relay, msg) -> {
            requestedTargets.add(String.valueOf(direct));
            return CompletableFuture.completedFuture(ConnectivityStatus.RELAYED);
        }, ownPeerId, "/ip4/192.168.1.20/tcp/9300/p2p/" + ownPeerId.value());

        Path savePath = tempDir.resolve("recv.bin");
        byte[] fileKey = com.p2pchat.filetransfer.FileKey.generate().bytes();
        String hash = com.p2pchat.filetransfer.FileChunker.sha256HexOfFile(
                Files.writeString(tempDir.resolve("src.bin"), "chunk-data"));
        var offer = new com.p2pchat.filetransfer.wire.FileOfferPayload(
                "tx-f6", embeddedDirect, "src.bin", 10L, hash,
                com.p2pchat.filetransfer.FileChunker.DEFAULT_CHUNK_SIZE_BYTES, 1, fileKey);
        handler.onFileOffer(bobPeerId, offer);
        handler.acceptFileTransfer("tx-f6", savePath);

        assertThat(requestedTargets).containsExactly(verifiedDirect);

        // Outgoing F-10b: unattached private targetDirectMultiaddr is scrubbed to null on chunk send.
        List<String> chunkTargets = new CopyOnWriteArrayList<>();
        var senderHandler = new DefaultFileTransferHandler(storage, DaemonEventListener.NONE);
        senderHandler.setDialPolicy(policy);
        senderHandler.attach((peer, direct, relay, msg) -> {
            chunkTargets.add(String.valueOf(direct));
            return CompletableFuture.completedFuture(ConnectivityStatus.RELAYED);
        }, ownPeerId, "/ip4/192.168.1.20/tcp/9300/p2p/" + ownPeerId.value());

        Path outFile = Files.writeString(tempDir.resolve("out.bin"), "hello-chunk");
        senderHandler.registerOutgoingTransfer(
                "tx-f10b", outFile, com.p2pchat.filetransfer.FileKey.fromBytes(fileKey),
                com.p2pchat.filetransfer.FileChunker.sha256HexOfFile(outFile),
                com.p2pchat.filetransfer.FileChunker.DEFAULT_CHUNK_SIZE_BYTES,
                bobPeerId, "/ip4/10.222.222.2/tcp/9300/p2p/" + bobPeerId.value(), OWN_RELAY);
        senderHandler.onFileChunkRequest(bobPeerId, new com.p2pchat.filetransfer.wire.FileChunkRequestPayload("tx-f10b", new int[]{0}));

        assertThat(chunkTargets).containsExactly("null");
    }

    private static final class RecordingNetwork implements PeerNetworkService {
        final List<String> directDialTargets = new CopyOnWriteArrayList<>();
        final List<RelayFrame> relayedFrames = new CopyOnWriteArrayList<>();

        @Override
        public void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) {
            directDialTargets.add(multiaddr);
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data) {
            directDialTargets.add(multiaddr);
        }

        @Override
        public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) {
            RelayController ctrl = new RelayController() {
                @Override
                public void send(RelayFrame frame) {
                    if (frame.type() == RelayFrameType.FORWARD) {
                        relayedFrames.add(frame);
                    }
                }

                @Override
                public void close() {
                }
            };
            onEvent.onConnected(PeerId.of(OWN_RELAY.substring(OWN_RELAY.lastIndexOf("/p2p/") + 5)), ctrl);
            return ctrl;
        }

        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) { }
        @Override public void stop() { }
        @Override public String[] listenAddresses() { return new String[0]; }
        @Override public long pingPeer(String multiaddr) { return 0; }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler) { }
        @Override public DiscoveryController connectToDiscovery(String discoveryMultiaddr) { throw new UnsupportedOperationException(); }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) { }
    }
}
