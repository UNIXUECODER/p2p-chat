package com.p2pchat.daemon.rpc;

import com.p2pchat.crypto.PreKeyBundleCodec;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.ForwardingDaemonEventListener;
import com.p2pchat.daemon.session.OutboxWorker;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.OnEnvelopeMessage;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.model.Contact;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.PeerRoute;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TrustRepliesAndTransfersTest {

    @TempDir
    Path tempDir;

    private final Map<String, InMemoryPeerNode> mesh = new ConcurrentHashMap<>();
    private final List<AutoCloseable> cleanup = new ArrayList<>();

    private InMemoryPeerNode alice;
    private InMemoryPeerNode bob;

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty("p2pchat.allowLoopbackDials", "true");
        alice = createNode("alice", "Alice", 9311);
        bob = createNode("bob", "Bob", 9312);
        seedMutualContactAndBundle(alice, bob);
        seedMutualContactAndBundle(bob, alice);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (int i = cleanup.size() - 1; i >= 0; i--) {
            cleanup.get(i).close();
        }
    }

    @Test
    void blocklistDropsInboundBeforeOpkConsumptionRejectsOutboundAndUnblocksCleanly() throws Exception {
        int aliceInitialPreKeys = alice.signalStore.countPreKeys();
        assertThat(aliceInitialPreKeys).isGreaterThan(0);

        // Alice blocks Bob before any session exists
        String blockResp = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.block\",\"params\":{\"peerId\":\""
                        + bob.peerId.value() + "\",\"reason\":\"spam\"}}");
        assertThat(blockResp).contains("\"blocked\":true");

        String listResp = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"contacts.blockedList\",\"params\":{}}");
        assertThat(listResp).contains(bob.peerId.value()).contains("\"reason\":\"spam\"");

        // Outbound send from Alice to blocked Bob is rejected with PEER_BLOCKED (-32011)
        String convId = ConversationIds.direct(alice.peerId, bob.peerId);
        String blockedSend = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"should fail\"}}");
        assertThat(blockedSend).contains("\"code\":-32011");

        // Inbound PreKey message from Bob to Alice must be dropped BEFORE decrypting or burning an OPK!
        bob.sessionManager.sendChatMessage(
                alice.peerId, alice.multiaddr, null,
                PreKeyBundleCodec.decode(alice.encodedPool, new java.util.Random(1)),
                convId, "unwanted hello").get(5, TimeUnit.SECONDS);
        Thread.sleep(150);

        assertThat(alice.signalStore.countPreKeys()).isEqualTo(aliceInitialPreKeys);
        assertThat(alice.storage.queryMessagesBefore(convId, null, 20).messages()).isEmpty();

        // Unblock Bob -> bidirectional messaging succeeds
        String unblockResp = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"contacts.unblock\",\"params\":{\"peerId\":\""
                        + bob.peerId.value() + "\"}}");
        assertThat(unblockResp).contains("\"unblocked\":true");

        String afterUnblock = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"hello after unblock\"}}");
        assertThat(afterUnblock).contains("\"state\":\"SENT\"");
    }

    @Test
    void replyToMessageIdAndInlineFileTransfersRoundTripThroughHistoryAndFilesList() throws Exception {
        String convId = ConversationIds.direct(alice.peerId, bob.peerId);
        String quotedUuid = UUID.randomUUID().toString();

        String sendResp = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"Replying inline!\",\"replyToMessageId\":\"" + quotedUuid + "\"}}");
        assertThat(sendResp).contains("\"state\":\"SENT\"");

        awaitCondition(() -> !bob.storage.queryMessagesBefore(convId, null, 10).messages().isEmpty());

        String bobHistory = bob.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"messages.history\",\"params\":{\"conversationId\":\""
                        + convId + "\"}}");
        assertThat(bobHistory)
                .contains("Replying inline!")
                .contains("\"replyToMessageId\":\"" + quotedUuid + "\"");

        // Now send a file from Alice -> Bob and accept it on Bob
        Path srcFile = tempDir.resolve("photo.bin");
        byte[] fileBytes = "inline-attachment-payload-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(srcFile, fileBytes);

        String fileSendResp = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"files.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"filePath\":\"" + escapeJson(srcFile.toString()) + "\"}}");
        assertThat(fileSendResp).contains("\"transferId\":");

        awaitCondition(() -> !bob.storage.listFileTransfers(convId).isEmpty());
        String transferId = bob.storage.listFileTransfers(convId).get(0).transferId();

        Path saveFile = tempDir.resolve("received-photo.bin");
        bob.rpc("{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"files.accept\",\"params\":{\"transferId\":\""
                + transferId + "\",\"savePath\":\"" + escapeJson(saveFile.toString()) + "\"}}");

        awaitCondition(() -> Files.exists(saveFile));
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(fileBytes);

        String aliceFilesList = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"files.list\",\"params\":{\"conversationId\":\""
                        + convId + "\"}}");
        assertThat(aliceFilesList)
                .contains("\"direction\":\"OUTGOING\"")
                .contains("\"fileName\":\"photo.bin\"");

        String bobFilesList = bob.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"files.list\",\"params\":{\"conversationId\":\""
                        + convId + "\"}}");
        assertThat(bobFilesList)
                .contains("\"direction\":\"INCOMING\"")
                .contains("\"state\":\"COMPLETED\"")
                .contains("received-photo.bin");
    }

    @Test
    void untrustedIdentityEmitsSecurityEventAndContactsResetSessionRecoversCleanly() throws Exception {
        String convId = ConversationIds.direct(alice.peerId, bob.peerId);

        // Establish initial verified session Alice -> Bob
        String firstSend = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"before reinstall\"}}");
        assertThat(firstSend).contains("\"state\":\"SENT\"");
        awaitCondition(() -> bob.storage.queryMessagesBefore(convId, null, 10).messages().size() == 1);
        alice.storage.setContactVerified(bob.peerId, true);

        // Simulate Bob reinstalling his device with a brand-new Signal IdentityKeyPair (same libp2p PeerId)
        bob.rotateSignalIdentitySimulatingReinstall();
        // Alice clears only her Signal session (or Bob initiates / Alice tries establishing against Bob's new bundle)
        alice.signalStore.deleteAllSessions(bob.peerId.value());
        alice.storage.upsertPeerRoute(new PeerRoute(
                bob.peerId, bob.multiaddr, null, "Bob", bob.encodedPool,
                System.currentTimeMillis(), 2L, System.currentTimeMillis()));

        // Alice tries to send -> Signal catches UntrustedIdentityException and emits event.security.identityChanged!
        String untrustedSend = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"held during key change\"}}");
        assertThat(untrustedSend).contains("\"failureReason\":\"UNTRUSTED_IDENTITY\"");
        awaitCondition(() -> alice.events.stream().anyMatch(e -> e.contains("event.security.identityChanged")));
        assertThat(alice.events).anyMatch(e ->
                e.contains("event.security.identityChanged") && e.contains(bob.peerId.value()));

        // User explicitly authorizes session reset via contacts.resetSession
        String resetResp = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":22,\"method\":\"contacts.resetSession\",\"params\":{\"peerId\":\""
                        + bob.peerId.value() + "\"}}");
        assertThat(resetResp).contains("\"sessionReset\":true");
        assertThat(alice.storage.getContact(bob.peerId).verified()).isFalse();

        // Update route with Bob's fresh bundle and send a fresh message -> succeeds!
        alice.storage.clearPeerPreKeyBundle(bob.peerId);
        alice.storage.upsertPeerRoute(new PeerRoute(
                bob.peerId, bob.multiaddr, null, "Bob", bob.encodedPool,
                System.currentTimeMillis(), 1L, System.currentTimeMillis()));
        String recoveredSend = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":23,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"recovered after reset\"}}");
        assertThat(recoveredSend).contains("\"state\":\"SENT\"");
        awaitCondition(() -> bob.storage.queryMessagesBefore(convId, null, 10).messages().stream()
                .anyMatch(m -> new String(m.plaintext(), StandardCharsets.UTF_8).equals("recovered after reset")));
    }

    private void seedMutualContactAndBundle(InMemoryPeerNode owner, InMemoryPeerNode target) {
        long now = System.currentTimeMillis();
        owner.storage.saveContact(new Contact(target.peerId, target.displayName, false, now));
        String convId = ConversationIds.direct(owner.peerId, target.peerId);
        owner.storage.saveConversation(new Conversation(convId, ConversationType.DIRECT, target.peerId.value(), now));
        owner.storage.upsertPeerRoute(new PeerRoute(
                target.peerId, target.multiaddr, null, target.displayName,
                target.encodedPool, now, 1L, now));
    }

    private InMemoryPeerNode createNode(String name, String displayName, int port) throws Exception {
        Path dir = tempDir.resolve(name);
        JavaIdentityService idService = new JavaIdentityService(dir);
        Identity id = idService.createIdentity(displayName);
        byte[] seed = idService.rawPrivateKeySeed();
        byte[] rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(id.publicKey());
        PeerId peerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(rawPub));
        String multiaddr = "/ip4/127.0.0.1/tcp/" + port + "/p2p/" + peerId.value();

        SqliteDatabase db = SqliteDatabase.openOrCreate(dir);
        cleanup.add(db);
        SqliteStorageService storage = new SqliteStorageService(db);
        PeerRoutingTable routing = new PeerRoutingTable(storage);

        SynchronizedSignalProtocolStore signalStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(db, IdentityKeyPair.generate(), 1000 + port));
        PreKeyManager preKeyManager = new PreKeyManager(signalStore);
        byte[] encodedPool = preKeyManager.ensurePoolReadyAndEncode();

        InMemoryPeerNode node = new InMemoryPeerNode(dir, displayName, idService, seed, peerId, multiaddr, db, storage, routing);
        node.signalStore = signalStore;
        node.encodedPool = encodedPool;
        node.startRuntime();
        mesh.put(multiaddr, node);
        return node;
    }

    private final class InMemoryPeerNode {
        final Path dir;
        final String displayName;
        final JavaIdentityService idService;
        final byte[] seed;
        final PeerId peerId;
        final String multiaddr;
        final SqliteDatabase db;
        final SqliteStorageService storage;
        final PeerRoutingTable routing;
        final List<String> events = new CopyOnWriteArrayList<>();

        SynchronizedSignalProtocolStore signalStore;
        byte[] encodedPool;
        SessionManager sessionManager;
        DefaultFileTransferHandler ftHandler;
        OutboxWorker outboxWorker;
        JsonRpcRouter router;
        volatile OnEnvelopeMessage inboundHandler;

        InMemoryPeerNode(Path dir, String displayName, JavaIdentityService idService, byte[] seed,
                         PeerId peerId, String multiaddr, SqliteDatabase db,
                         SqliteStorageService storage, PeerRoutingTable routing) {
            this.dir = dir;
            this.displayName = displayName;
            this.idService = idService;
            this.seed = seed;
            this.peerId = peerId;
            this.multiaddr = multiaddr;
            this.db = db;
            this.storage = storage;
            this.routing = routing;
        }

        void startRuntime() {
            ForwardingDaemonEventListener listener = new ForwardingDaemonEventListener();
            PeerNetworkService net = new PeerNetworkService() {
                @Override
                public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage handler) {
                    inboundHandler = handler;
                }

                @Override
                public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage handler,
                                  RelayEventHandler relayHandler) {
                    inboundHandler = handler;
                }

                @Override
                public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage envelopeHandler,
                                  RelayEventHandler relayHandler, DiscoveryRequestHandler discoveryHandler) {
                    inboundHandler = envelopeHandler;
                }

                @Override
                public void stop() {
                }

                @Override
                public String[] listenAddresses() {
                    return new String[]{multiaddr};
                }

                @Override
                public long pingPeer(String addr) {
                    return 1L;
                }

                @Override
                public void sendEnvelope(String targetMultiaddr, byte[] envelopeBytes) {
                    InMemoryPeerNode target = mesh.get(targetMultiaddr);
                    if (target == null || target.inboundHandler == null) {
                        throw new IllegalStateException("Peer unreachable: " + targetMultiaddr);
                    }
                    target.inboundHandler.onMessage(peerId, envelopeBytes);
                }

                @Override
                public void sendEnvelope(String targetMultiaddr, byte[] envelopeBytes, long timeoutMillis) {
                    sendEnvelope(targetMultiaddr, envelopeBytes);
                }

                @Override
                public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler handler) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public DiscoveryController connectToDiscovery(String discoveryMultiaddr) {
                    throw new UnsupportedOperationException();
                }
            };

            ftHandler = new DefaultFileTransferHandler(storage, listener);
            sessionManager = new SessionManager(net, storage, signalStore, ftHandler, listener);
            sessionManager.start(0, seed);
            sessionManager.setRouteLookup(routing::get);
            cleanup.add(sessionManager::close);

            ContactService cs = new ContactService(
                    (addr, target) -> CompletableFuture.completedFuture(new DiscoveryLookupResult(false, null)),
                    storage, routing, null, Duration.ofSeconds(1), System::currentTimeMillis);
            cleanup.add(cs);

            outboxWorker = new OutboxWorker(storage, sessionManager, routing, listener, cs::refreshRoute, s -> { });
            cleanup.add(outboxWorker);

            router = new JsonRpcRouter(idService, dir, sessionManager, net, storage, routing, cs);
            router.setOutboxWorker(outboxWorker);
            router.attachEventBroadcaster(events::add);
            listener.setDelegate(router);
        }

        void rotateSignalIdentitySimulatingReinstall() throws Exception {
            sessionManager.close();
            try (var stmt = db.connection().createStatement()) {
                stmt.execute("DELETE FROM signal_sessions");
                stmt.execute("DELETE FROM signal_identities");
                stmt.execute("DELETE FROM signal_pre_keys");
                stmt.execute("DELETE FROM signal_signed_pre_keys");
                stmt.execute("DELETE FROM signal_kyber_pre_keys");
            }
            signalStore = new SynchronizedSignalProtocolStore(
                    new SqliteSignalProtocolStore(db, IdentityKeyPair.generate(), 2026));
            PreKeyManager pkm = new PreKeyManager(signalStore);
            encodedPool = pkm.ensurePoolReadyAndEncode();
            startRuntime();
        }

        String rpc(String json) {
            return router.handle(json).join();
        }
    }

    private static String escapeJson(String raw) {
        return raw.replace("\\", "\\\\");
    }

    private static void awaitCondition( BooleanCheck check ) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            if (check.ok()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(check.ok()).as("condition timed out").isTrue();
    }

    @FunctionalInterface
    private interface BooleanCheck {
        boolean ok() throws Exception;
    }
}
