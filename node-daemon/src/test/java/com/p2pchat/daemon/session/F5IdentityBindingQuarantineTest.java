package com.p2pchat.daemon.session;

import com.p2pchat.crypto.EncryptedFrame;
import com.p2pchat.crypto.EncryptedFrameCodec;
import com.p2pchat.crypto.LibsignalSecureSessionService;
import com.p2pchat.crypto.PreKeyBundleFactory;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.messaging.HlcTimestamp;
import com.p2pchat.messaging.wire.ChatMessageCodec;
import com.p2pchat.messaging.wire.ChatMessagePayload;
import com.p2pchat.messaging.wire.ChatWireMessage;
import com.p2pchat.messaging.wire.HandshakeInitPayload;
import com.p2pchat.messaging.wire.HandshakeMessageCodec;
import com.p2pchat.messaging.wire.HandshakeResponsePayload;
import com.p2pchat.messaging.wire.HandshakeWireMessage;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.OnEnvelopeMessage;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-5 / DR-4 regression tests: verifies that inbound TOFU Signal identities are marked provisional
 * in {@code signal_identities} (V006), verified via Ed25519 identity-binding signatures against the
 * libp2p peer ID, quarantined (<= 60 s, <= 32 msgs, memory only) when messages arrive prior to
 * binding verification, and cleanly deleted (alongside Signal sessions) on forgery or expiry so the
 * legitimate peer is never bricked.
 */
class F5IdentityBindingQuarantineTest {

    @Test
    void forgedFirstContactIsRejectedLeavesNoPinnedIdentityAndAllowsLegitimatePeerAfterward(@TempDir Path tempDir)
            throws Exception {
        PeerNode bob = createNode(tempDir.resolve("bob"), 9201);
        PeerNode victimAlice = createNode(tempDir.resolve("alice"), 9202);
        PeerNode eve = createNode(tempDir.resolve("eve"), 9203);
        try {
            PreKeyBundle bobBundleForEve = bob.generateBundle(10, 1);
            PreKeyBundle bobBundleForAlice = bob.generateBundle(11, 2);

            // Simulate a hostile relay/forger Eve: creates a real Signal session using Bob's bundle,
            // sends HandshakeInit signed by EVE (wrong peer identity), attributed as victimAlice.
            var eveStore = new InMemorySignalProtocolStore(IdentityKeyPair.generate(), 3001);
            var eveSessions = new LibsignalSecureSessionService(
                    eveStore, new SignalProtocolAddress(eve.peerId.value(), 1));
            eveSessions.establishSession(new SignalProtocolAddress(bob.peerId.value(), 1), bobBundleForEve);
            byte[] eveForgedSig = Ed25519RecordKeys.signIdentityBinding(
                    eve.privateKeySeed, eve.peerId.value(), bob.peerId.value(),
                    eveStore.getIdentityKeyPair().getPublicKey().serialize());
            byte[] forgedInitWire = EncryptedFrameCodec.encode(eveSessions.encrypt(
                    new SignalProtocolAddress(bob.peerId.value(), 1),
                    HandshakeMessageCodec.encode(new HandshakeInitPayload(
                            victimAlice.address, Set.of("file-transfer", "identity-binding"), eveForgedSig))));

            bob.sessionManager.submitInboundEnvelopeForTesting(victimAlice.peerId, forgedInitWire)
                    .get(5, TimeUnit.SECONDS);

            // Rejection MUST erase Eve's provisionally pinned Signal identity AND Signal session.
            SignalProtocolAddress aliceOnBob = new SignalProtocolAddress(victimAlice.peerId.value(), 1);
            assertThat(bob.signalStore.getIdentity(aliceOnBob)).isNull();
            assertThat(bob.signalStore.containsSession(aliceOnBob)).isFalse();
            assertThat(bob.signalStore.isIdentityProvisional(aliceOnBob)).isFalse();

            // Now the legitimate VictimAlice initiates contact cleanly via SessionManager.sendChatMessage.
            String convId = ConversationIds.direct(victimAlice.peerId, bob.peerId);
            victimAlice.sessionManager.sendChatMessage(
                    bob.peerId, bob.address, null, bobBundleForAlice, convId, "Genuine hello from Alice")
                    .get(5, TimeUnit.SECONDS);

            awaitSentCount(victimAlice.network.sentFrames, 2);
            assertThat(victimAlice.network.sentFrames).hasSize(2);
            for (SentFrame frame : victimAlice.network.sentFrames) {
                bob.sessionManager.submitInboundEnvelopeForTesting(victimAlice.peerId, frame.data)
                        .get(5, TimeUnit.SECONDS);
            }

            assertThat(bob.signalStore.getIdentity(aliceOnBob)).isNotNull();
            assertThat(bob.signalStore.isIdentityProvisional(aliceOnBob)).isFalse();
            assertThat(bob.sessionManager.peerSupports(victimAlice.peerId, "identity-binding")).isTrue();
            assertThat(countMessages(bob.db)).isEqualTo(1);

            // Bob's HandshakeResponse + DeliveryReceipt go back to Alice; Alice's NEXT outbound chat
            // message stops attaching identityBindingSignature (DR-4: until peer's first reply).
            awaitSentCount(bob.network.sentFrames, 2);
            assertThat(bob.network.sentFrames).hasSize(2);
            for (SentFrame reply : bob.network.sentFrames) {
                victimAlice.sessionManager.submitInboundEnvelopeForTesting(bob.peerId, reply.data)
                        .get(5, TimeUnit.SECONDS);
            }
            assertThat(victimAlice.sessionManager.peerSupports(bob.peerId, "identity-binding")).isTrue();

            victimAlice.network.sentFrames.clear();
            victimAlice.sessionManager.sendChatMessage(
                    bob.peerId, bob.address, null, null, convId, "Second message after Bob replied")
                    .get(5, TimeUnit.SECONDS);
            assertThat(victimAlice.network.sentFrames).hasSize(1);
            EncryptedFrame secondEnc = EncryptedFrameCodec.decode(victimAlice.network.sentFrames.get(0).data);
            // Bob decrypts second message; deliver via handleInboundEnvelope and confirm binding omitted.
            byte[] secondPlain = bob.decryptRawForInspect(victimAlice.peerId, secondEnc);
            ChatMessagePayload secondDecoded = (ChatMessagePayload) ChatMessageCodec.decode(secondPlain);
            assertThat(secondDecoded.identityBindingSignature()).isNull();
        } finally {
            eve.close();
            victimAlice.close();
            bob.close();
        }
    }

    @Test
    void messageArrivingBeforeBindingIsQuarantinedInMemoryAndReleasedWhenHandshakeVerifies(@TempDir Path tempDir)
            throws Exception {
        PeerNode bob = createNode(tempDir.resolve("bob"), 9211);
        PeerNode alice = createNode(tempDir.resolve("alice"), 9212);
        try {
            PreKeyBundle bobBundle = bob.generateBundle(20, 1);
            var aliceSessions = new LibsignalSecureSessionService(
                    alice.signalStore, new SignalProtocolAddress(alice.peerId.value(), 1));
            SignalProtocolAddress bobAddr = new SignalProtocolAddress(bob.peerId.value(), 1);
            aliceSessions.establishSession(bobAddr, bobBundle);

            String msgId = UUID.randomUUID().toString();
            String convId = ConversationIds.direct(alice.peerId, bob.peerId);
            ChatMessagePayload noBindingChat = new ChatMessagePayload(
                    msgId, alice.address, new HlcTimestamp(System.currentTimeMillis(), 0, alice.peerId.value()),
                    convId, "text/plain", "early chat before handshake".getBytes(StandardCharsets.UTF_8), null, null);
            byte[] chatWire = EncryptedFrameCodec.encode(aliceSessions.encrypt(bobAddr, ChatMessageCodec.encode(noBindingChat)));

            byte[] aliceBinding = Ed25519RecordKeys.signIdentityBinding(
                    alice.privateKeySeed, alice.peerId.value(), bob.peerId.value(),
                    alice.signalStore.getIdentityKeyPair().getPublicKey().serialize());
            HandshakeInitPayload init = new HandshakeInitPayload(
                    alice.address, Set.of("file-transfer", "identity-binding"), aliceBinding);
            byte[] initWire = EncryptedFrameCodec.encode(aliceSessions.encrypt(bobAddr, HandshakeMessageCodec.encode(init)));

            // Deliver Chat BEFORE HandshakeInit: identity is provisional, chat stays in memory quarantine.
            bob.sessionManager.submitInboundEnvelopeForTesting(alice.peerId, chatWire).get(5, TimeUnit.SECONDS);

            SignalProtocolAddress aliceOnBob = new SignalProtocolAddress(alice.peerId.value(), 1);
            assertThat(bob.signalStore.isIdentityProvisional(aliceOnBob)).isTrue();
            assertThat(bob.storage.hasMessage(msgId)).isFalse();
            assertThat(countMessages(bob.db)).isZero();

            // Deliver valid HandshakeInit: promotes identity, releases quarantined chat to DB, replies.
            bob.sessionManager.submitInboundEnvelopeForTesting(alice.peerId, initWire).get(5, TimeUnit.SECONDS);

            assertThat(bob.signalStore.isIdentityProvisional(aliceOnBob)).isFalse();
            assertThat(bob.storage.hasMessage(msgId)).isTrue();
            assertThat(countMessages(bob.db)).isEqualTo(1);
            // Bob sent both HandshakeResponse and DeliveryReceipt for the released chat message.
            awaitSentCount(bob.network.sentFrames, 2);
            assertThat(bob.network.sentFrames).hasSize(2);
            List<byte[]> replies = bob.network.sentFrames.stream().map(SentFrame::data).toList();
            assertThat(replies).isNotEmpty();
        } finally {
            alice.close();
            bob.close();
        }
    }

    @Test
    void quarantinedMessageFromForgerIsDiscardedAtTimeoutAndNeverPersisted(@TempDir Path tempDir) throws Exception {
        PeerNode bob = createNode(tempDir.resolve("bob"), 9221);
        PeerNode victimAlice = createNode(tempDir.resolve("alice"), 9222);
        try {
            bob.sessionManager.setQuarantineLimitsForTesting(Duration.ofMillis(80), 32);
            PreKeyBundle bobBundleForForger = bob.generateBundle(30, 1);
            PreKeyBundle bobBundleForAlice = bob.generateBundle(31, 2);

            var forgerStore = new InMemorySignalProtocolStore(IdentityKeyPair.generate(), 4001);
            var forgerSessions = new LibsignalSecureSessionService(forgerStore, new SignalProtocolAddress("forger", 1));
            SignalProtocolAddress bobAddr = new SignalProtocolAddress(bob.peerId.value(), 1);
            forgerSessions.establishSession(bobAddr, bobBundleForForger);

            String forgedMsgId = UUID.randomUUID().toString();
            String convId = ConversationIds.direct(victimAlice.peerId, bob.peerId);
            ChatMessagePayload forgedChat = new ChatMessagePayload(
                    forgedMsgId, victimAlice.address,
                    new HlcTimestamp(System.currentTimeMillis(), 0, victimAlice.peerId.value()),
                    convId, "text/plain", "forged pending msg".getBytes(StandardCharsets.UTF_8), null, null);
            byte[] wire = EncryptedFrameCodec.encode(forgerSessions.encrypt(bobAddr, ChatMessageCodec.encode(forgedChat)));

            bob.sessionManager.submitInboundEnvelopeForTesting(victimAlice.peerId, wire).get(5, TimeUnit.SECONDS);

            SignalProtocolAddress aliceOnBob = new SignalProtocolAddress(victimAlice.peerId.value(), 1);
            assertThat(bob.signalStore.isIdentityProvisional(aliceOnBob)).isTrue();
            assertThat(bob.storage.hasMessage(forgedMsgId)).isFalse();

            // Wait for quarantine timeout scheduler to expire the provisional identity & discard queue.
            long deadline = System.currentTimeMillis() + 3000;
            while (bob.signalStore.getIdentity(aliceOnBob) != null && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertThat(bob.signalStore.getIdentity(aliceOnBob)).isNull();
            assertThat(bob.signalStore.containsSession(aliceOnBob)).isFalse();
            assertThat(bob.storage.hasMessage(forgedMsgId)).isFalse();

            // Legitimate VictimAlice can connect after expiry cleanly.
            victimAlice.sessionManager.sendChatMessage(
                    bob.peerId, bob.address, null, bobBundleForAlice, convId, "Legitimate Alice")
                    .get(5, TimeUnit.SECONDS);
            for (SentFrame frame : victimAlice.network.sentFrames) {
                bob.sessionManager.submitInboundEnvelopeForTesting(victimAlice.peerId, frame.data)
                        .get(5, TimeUnit.SECONDS);
            }
            assertThat(bob.signalStore.isIdentityProvisional(aliceOnBob)).isFalse();
            assertThat(countMessages(bob.db)).isEqualTo(1);
        } finally {
            victimAlice.close();
            bob.close();
        }
    }

    @Test
    void quarantineCapsQueuedMessagesAt32PerProvisionalPeer(@TempDir Path tempDir) throws Exception {
        PeerNode bob = createNode(tempDir.resolve("bob"), 9231);
        PeerNode alice = createNode(tempDir.resolve("alice"), 9232);
        try {
            PreKeyBundle bobBundle = bob.generateBundle(40, 1);
            var aliceSessions = new LibsignalSecureSessionService(
                    alice.signalStore, new SignalProtocolAddress(alice.peerId.value(), 1));
            SignalProtocolAddress bobAddr = new SignalProtocolAddress(bob.peerId.value(), 1);
            aliceSessions.establishSession(bobAddr, bobBundle);

            String convId = ConversationIds.direct(alice.peerId, bob.peerId);
            long baseTs = System.currentTimeMillis();
            for (int i = 0; i < 36; i++) {
                ChatMessagePayload chat = new ChatMessagePayload(
                        UUID.randomUUID().toString(), alice.address,
                        new HlcTimestamp(baseTs + i, 0, alice.peerId.value()),
                        convId, "text/plain", ("msg-" + i).getBytes(StandardCharsets.UTF_8), null, null);
                byte[] wire = EncryptedFrameCodec.encode(aliceSessions.encrypt(bobAddr, ChatMessageCodec.encode(chat)));
                bob.sessionManager.submitInboundEnvelopeForTesting(alice.peerId, wire).get(5, TimeUnit.SECONDS);
            }
            assertThat(countMessages(bob.db)).isZero();

            byte[] aliceBinding = Ed25519RecordKeys.signIdentityBinding(
                    alice.privateKeySeed, alice.peerId.value(), bob.peerId.value(),
                    alice.signalStore.getIdentityKeyPair().getPublicKey().serialize());
            HandshakeInitPayload init = new HandshakeInitPayload(
                    alice.address, Set.of("file-transfer", "identity-binding"), aliceBinding);
            byte[] initWire = EncryptedFrameCodec.encode(aliceSessions.encrypt(bobAddr, HandshakeMessageCodec.encode(init)));
            bob.sessionManager.submitInboundEnvelopeForTesting(alice.peerId, initWire).get(5, TimeUnit.SECONDS);

            assertThat(countMessages(bob.db)).isEqualTo(SessionManager.DEFAULT_MAX_QUARANTINED_MESSAGES_PER_PEER);
        } finally {
            alice.close();
            bob.close();
        }
    }

    private static void awaitSentCount(List<SentFrame> sent, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (sent.size() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    private static PeerNode createNode(Path dir, int port) throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(kp.getPublic().getEncoded());
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        byte[] rawSeed = Arrays.copyOfRange(pkcs8, pkcs8.length - 32, pkcs8.length);
        PeerId peerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(rawPub));
        String addr = "/ip4/192.168.1." + (port % 200) + "/tcp/" + port + "/p2p/" + peerId.value();

        SqliteDatabase db = SqliteDatabase.openOrCreate(dir);
        SqliteStorageService storage = new SqliteStorageService(db);
        SynchronizedSignalProtocolStore signalStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(db, IdentityKeyPair.generate(), port));
        FakeNetwork network = new FakeNetwork(addr);
        SessionManager sessionManager = new SessionManager(network, storage, signalStore, new FileTransferHandler() {
        });
        sessionManager.start(port, rawSeed);
        sessionManager.setDialPolicyForTesting(DialPolicy.permitAll());
        return new PeerNode(peerId, addr, rawSeed, db, storage, signalStore, network, sessionManager);
    }

    private static int countMessages(SqliteDatabase db) throws Exception {
        try (Statement stmt = db.connection().createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM messages")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private record SentFrame(String multiaddr, byte[] data) {
    }

    private static final class PeerNode implements AutoCloseable {
        final PeerId peerId;
        final String address;
        final byte[] privateKeySeed;
        final SqliteDatabase db;
        final SqliteStorageService storage;
        final SynchronizedSignalProtocolStore signalStore;
        final FakeNetwork network;
        final SessionManager sessionManager;

        PeerNode(PeerId peerId, String address, byte[] privateKeySeed, SqliteDatabase db,
                 SqliteStorageService storage, SynchronizedSignalProtocolStore signalStore,
                 FakeNetwork network, SessionManager sessionManager) {
            this.peerId = peerId;
            this.address = address;
            this.privateKeySeed = privateKeySeed;
            this.db = db;
            this.storage = storage;
            this.signalStore = signalStore;
            this.network = network;
            this.sessionManager = sessionManager;
        }

        PreKeyBundle generateBundle(int ignoredSignedId, int ignoredOpkId) throws Exception {
            return PreKeyBundleFactory.create(signalStore);
        }

        byte[] decryptRawForInspect(PeerId sender, EncryptedFrame frame) throws Exception {
            var svc = new LibsignalSecureSessionService(signalStore, new SignalProtocolAddress(peerId.value(), 1));
            return svc.decrypt(new SignalProtocolAddress(sender.value(), 1), frame);
        }

        @Override
        public void close() throws Exception {
            sessionManager.close();
            db.close();
        }
    }

    private static final class FakeNetwork implements PeerNetworkService {
        private final String address;
        final CopyOnWriteArrayList<SentFrame> sentFrames = new CopyOnWriteArrayList<>();

        FakeNetwork(String address) {
            this.address = address;
        }

        @Override
        public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) {
        }

        @Override
        public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage,
                          RelayEventHandler relayEventHandler) {
        }

        @Override
        public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage,
                          RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) {
        }

        @Override
        public void stop() {
        }

        @Override
        public String[] listenAddresses() {
            return new String[]{address};
        }

        @Override
        public long pingPeer(String multiaddr) {
            return 1L;
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data) {
            sentFrames.add(new SentFrame(multiaddr, data));
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) {
            sentFrames.add(new SentFrame(multiaddr, data));
        }

        @Override
        public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) {
            throw new UnsupportedOperationException("No relay needed in F5 unit test");
        }

        @Override
        public DiscoveryController connectToDiscovery(String discoveryMultiaddr) {
            throw new UnsupportedOperationException("No discovery needed in F5 unit test");
        }
    }
}
