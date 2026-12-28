package com.p2pchat.daemon.rpc;

import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.contact.InviteCode;
import com.p2pchat.daemon.contact.InviteCodeCodec;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.session.DaemonEventListener;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.IdentityNotFoundException;
import com.p2pchat.identity.IdentityService;
import com.p2pchat.model.DeviceId;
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
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.PeerRoute;
import com.p2pchat.storage.model.TransferState;

import com.p2pchat.crypto.PreKeyBundleFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.state.PreKeyBundle;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M6g-4: exercises {@link JsonRpcRouter} against a real, fully-started {@link SessionManager}
 * (real SQLite, real {@link SqliteSignalProtocolStore}) — only {@link PeerNetworkService} is
 * faked, since {@code SessionManager.localPeerId()} derives entirely from whatever {@link
 * FakeNetwork#listenAddresses()} returns (confirmed by reading {@code SessionManager.start}'s
 * real body, not assumed), so this test controls it directly without needing real jvm-libp2p.
 * Calls {@link JsonRpcRouter#handle} directly rather than {@link JsonRpcRouter#onMessage} — see
 * that method's own Javadoc for why {@code WebSocketSession} couldn't be constructed here at all.
 *
 * <p>Deliberately does not attempt a genuine discovery-verified {@code contacts.add} success —
 * that would require fabricating a validly Ed25519-signed {@code DiscoveryRecord} payload, real
 * cryptographic construction this test cannot verify by compiling in isolation the way the rest
 * of this test can. {@link #contactsAddIsIdempotentForAnExistingContact} instead exercises {@code
 * ContactService}'s own documented idempotent short-circuit (a real, already-covered behavior —
 * see {@code ContactService.addContact}'s own Javadoc) to reach the router's success-mapping path
 * without needing one.
 */
class JsonRpcRouterTest {

    @TempDir
    Path tempDir;

    private SqliteDatabase database;
    private SqliteStorageService storage;
    private PeerRoutingTable routingTable;
    private FakeNetwork fakeNetwork;
    private DefaultFileTransferHandler fileTransferHandler;
    private SessionManager sessionManager;
    private FakeIdentityService identityService;
    private volatile ContactService.DiscoveryLookup discoveryLookup;
    private ContactService contactService;
    private AtomicLong clockMillis;
    private JsonRpcRouter router;

    private static final String OWN_PEER_ID = "12D3KooWMe";

    @BeforeEach
    void setUp() throws Exception {
        database = SqliteDatabase.openOrCreate(tempDir);
        storage = new SqliteStorageService(database);
        routingTable = new PeerRoutingTable(storage);
        fakeNetwork = new FakeNetwork(new String[]{"/ip4/127.0.0.1/tcp/9200/p2p/" + OWN_PEER_ID});

        SqliteSignalProtocolStore signalStore = new SqliteSignalProtocolStore(database, IdentityKeyPair.generate(), 1001);
        SynchronizedSignalProtocolStore synchronizedStore = new SynchronizedSignalProtocolStore(signalStore);

        fileTransferHandler = new DefaultFileTransferHandler(storage, DaemonEventListener.NONE);
        sessionManager = new SessionManager(fakeNetwork, storage, synchronizedStore,
                fileTransferHandler, DaemonEventListener.NONE);
        sessionManager.start(0, new byte[32]);

        identityService = new FakeIdentityService();
        clockMillis = new AtomicLong(1_000_000L);
        discoveryLookup = (discoveryAddress, targetPeerId) -> CompletableFuture.completedFuture(
                new DiscoveryLookupResult(false, null));
        contactService = new ContactService((discoveryAddress, targetPeerId) -> discoveryLookup.lookup(discoveryAddress, targetPeerId),
                storage, routingTable, null, Duration.ofSeconds(5), clockMillis::get);

        router = new JsonRpcRouter(identityService, tempDir, sessionManager, fakeNetwork, storage,
                routingTable, contactService, clockMillis::get, JsonRpcRouter.DEFAULT_BUNDLE_REFRESH_AGE);
    }

    @AfterEach
    void tearDown() throws Exception {
        fileTransferHandler.close();
        sessionManager.close();
        database.close();
    }

    private String send(String requestJson) {
        return router.handle(requestJson).join();
    }

    // ==================================================================== envelope-level

    @Test
    void malformedJsonProducesParseError() {
        String response = send("not json at all {{{");

        assertThat(response).contains("\"code\":-32700");
    }

    @Test
    void unknownMethodProducesMethodNotFound() {
        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"not.a.real.method\"}");

        assertThat(response).contains("\"code\":-32601");
    }

    @Test
    void notificationProducesNoResponseAtAll() {
        String response = send("{\"jsonrpc\":\"2.0\",\"method\":\"contacts.list\"}");

        assertThat(response).isNull();
    }

    @Test
    void batchOfTwoProducesOneArrayWithTwoResponses() {
        String response = send("[" +
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.list\"}," +
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"network.status\"}" +
                "]");

        assertThat(response).startsWith("[").endsWith("]");
        assertThat(response).contains("\"id\":1").contains("\"id\":2");
    }

    @Test
    void batchWhereEveryElementIsANotificationProducesNoResponseAtAll() {
        String response = send("[" +
                "{\"jsonrpc\":\"2.0\",\"method\":\"contacts.list\"}," +
                "{\"jsonrpc\":\"2.0\",\"method\":\"network.status\"}" +
                "]");

        assertThat(response).isNull();
    }

    @Test
    void emptyBatchArrayIsInvalidRequest() {
        String response = send("[]");

        assertThat(response).contains("\"code\":-32600");
    }

    // ==================================================================== identity.*

    @Test
    void identityGetReturnsTheCanonicalLibp2pPeerId() {
        identityService.identity = new Identity("app-hex-id", "Alice", new byte[]{9}, 500L);

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.get\"}");

        assertThat(response).contains("\"peerId\":\"" + OWN_PEER_ID + "\"");
        assertThat(response).contains("\"displayName\":\"Alice\"");
    }

    @Test
    void identityGetMapsMissingIdentityToInvalidRequest() {
        identityService.throwNotFound = true;

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.get\"}");

        assertThat(response).contains("\"code\":-32600");
    }

    @Test
    void identityCreateRefusesToOverwriteAnExistingIdentity() {
        identityService.identity = new Identity("app-hex-id", "Alice", new byte[]{9}, 500L);

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.create\",\"params\":{\"displayName\":\"Mallory\"}}");

        assertThat(response).contains("\"code\":-32600");
        assertThat(identityService.createCalled).isFalse();
    }

    @Test
    void identityCreateWithARejectedDisplayNameIsInvalidParamsNotAnInternalError() {
        // F-13b: the real JavaIdentityService rejects control characters / overlong names with an
        // IllegalArgumentException; the router must surface that as the client's mistake.
        identityService.createThrows = new IllegalArgumentException("displayName must not contain control or line-break characters");

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.create\",\"params\":{\"displayName\":\"bad\"}}");

        assertThat(response).contains("\"code\":-32602");
        assertThat(response).contains("control or line-break");
        assertThat(response).doesNotContain("-32603");
    }

    // ==================================================================== contacts.*

    @Test
    void contactsAddIsIdempotentForAnExistingContact() {
        PeerId bobPeerId = PeerId.of("12D3KooWBob");
        storage.saveContact(new Contact(bobPeerId, "Bob", true, 100L));
        String inviteCode = InviteCodeCodec.encode(new InviteCode(bobPeerId, null, "Bob"));

        String response = send(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\"" + inviteCode + "\"}}");

        assertThat(response).contains("\"peerId\":\"12D3KooWBob\"");
        assertThat(response).doesNotContain("\"error\"");
    }

    @Test
    void contactsAddMapsMalformedInviteCodeToMalformedRecord() {
        String response = send(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\"not-a-real-invite-code\"}}");

        assertThat(response).contains("\"code\":-32002"); // MALFORMED_RECORD
    }

    @Test
    void contactsAddMapsPeerNotFoundToPeerUnreachable() {
        String inviteCode = InviteCodeCodec.encode(
                new InviteCode(PeerId.of("12D3KooWUnknown"), "/ip4/127.0.0.1/tcp/9400/p2p/12D3KooWDiscovery", "Unknown"));

        String response = send(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\"" + inviteCode + "\"}}");

        assertThat(response).contains("\"code\":-32000"); // PEER_UNREACHABLE
    }

    @Test
    void contactsListReturnsEveryStoredContact() {
        storage.saveContact(new Contact(PeerId.of("12D3KooWA"), "A", false, 1L));
        storage.saveContact(new Contact(PeerId.of("12D3KooWB"), "B", true, 2L));

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.list\"}");

        assertThat(response).contains("12D3KooWA").contains("12D3KooWB");
    }

    // ==================================================================== conversations.* / files.* deferrals

    @Test
    void conversationsCreateGroupIsDeferredWithMethodNotFound() {
        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"conversations.createGroup\"}");

        assertThat(response).contains("\"code\":-32601");
        assertThat(response).contains("future version");
    }

    @Test
    void filesCancelCancelsRegisteredOutgoingTransferOrReportsFalse() throws Exception {
        java.nio.file.Path src = java.nio.file.Files.writeString(tempDir.resolve("cancel-me.bin"), "abc");
        PeerId bobId = PeerId.of("12D3KooWCancelBob11111111111111111111111111");
        String conversationId = "conv-cancel-" + bobId.value();
        storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                conversationId, com.p2pchat.storage.model.ConversationType.DIRECT, bobId.value(), 1L));
        try (SqliteDatabase bobDb = SqliteDatabase.openOrCreate(tempDir.resolve("bob-cancel"))) {
            var bobStore = new SynchronizedSignalProtocolStore(
                    new SqliteSignalProtocolStore(bobDb, IdentityKeyPair.generate(), 4002));
            byte[] pool = new PreKeyManager(bobStore).ensurePoolReadyAndEncode();
            routingTable.upsert(new PeerRoute(
                    bobId, "/ip4/203.0.113.77/tcp/9312/p2p/" + bobId.value(), null, "Bob", pool, clockMillis.get()));

            String sendResp = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"files.send\",\"params\":"
                    + "{\"conversationId\":\"" + conversationId + "\",\"filePath\":\""
                    + src.toString().replace("\\", "\\\\") + "\"}}");
            var m = java.util.regex.Pattern.compile("\"transferId\":\"([^\"]+)\"").matcher(sendResp);
            assertThat(m.find()).isTrue();
            String transferId = m.group(1);

            String cancelResp = send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"files.cancel\",\"params\":"
                    + "{\"transferId\":\"" + transferId + "\"}}");
            assertThat(cancelResp).doesNotContain("\"error\"").contains("\"cancelled\":true");
        }
    }

    // ==================================================================== messages.*

    @Test
    void messagesSendRejectsNonTextPlainContentType() {
        String conversationId = "direct-12D3KooWBob-" + OWN_PEER_ID;
        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.send\",\"params\":"
                + "{\"conversationId\":\"" + conversationId + "\",\"contentType\":\"text/markdown\",\"content\":\"hi\"}}");

        assertThat(response).contains("\"code\":-32602"); // invalid params
    }

    @Test
    void messagesSendRejectsAnUnknownConversationWithUnknownConversationError() {
        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.send\",\"params\":"
                + "{\"conversationId\":\"conv-does-not-exist\",\"content\":\"hi\"}}");

        assertThat(response).contains("\"code\":-32006");
    }

    @Test
    void messagesSendRejectsDirectConversationTargetingSelf() {
        storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                "conv-self", com.p2pchat.storage.model.ConversationType.DIRECT, OWN_PEER_ID, 1L));

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.send\",\"params\":"
                + "{\"conversationId\":\"conv-self\",\"content\":\"hi\"}}");

        assertThat(response).contains("\"code\":-32602");
    }

    @Test
    void messagesSendSucceedsAgainstAKnownPeerUsingOpaqueConversationIdAndReturnsMessageIdAndState() {
        String bobPeerId = "12D3KooWBob";
        String conversationId = "opaque-conv-bob";
        storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                conversationId, com.p2pchat.storage.model.ConversationType.DIRECT, bobPeerId, 1L));

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.send\",\"params\":"
                + "{\"conversationId\":\"" + conversationId + "\",\"content\":\"hello\"}}");

        assertThat(response).contains("\"messageId\"").contains("\"state\":\"FAILED\"");
        assertThat(response).doesNotContain("\"error\"");
    }

    @Test
    void messagesRetryResendsFailedMessageAndRejectsDeliveredMessage() throws Exception {
        PeerId bobId = PeerId.of("12D3KooWRetryBob111111111111111111111111111");
        String conversationId = "conv-retry-" + bobId.value();
        storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                conversationId, com.p2pchat.storage.model.ConversationType.DIRECT, bobId.value(), 1L));

        String initialResp = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.send\",\"params\":"
                + "{\"conversationId\":\"" + conversationId + "\",\"content\":\"retry via rpc\"}}");
        assertThat(initialResp).contains("\"failureReason\":\"NO_SESSION_NO_BUNDLE\"");

        var matcher = java.util.regex.Pattern.compile("\"messageId\":\"([^\"]+)\"").matcher(initialResp);
        assertThat(matcher.find()).isTrue();
        String messageId = matcher.group(1);
        assertThat(storage.getMessage(messageId).state()).isEqualTo(DeliveryState.FAILED);

        try (SqliteDatabase bobDb = SqliteDatabase.openOrCreate(tempDir.resolve("bob-retry"))) {
            var bobStore = new SynchronizedSignalProtocolStore(
                    new SqliteSignalProtocolStore(bobDb, IdentityKeyPair.generate(), 4001));
            byte[] pool = new PreKeyManager(bobStore).ensurePoolReadyAndEncode();
            routingTable.upsert(new PeerRoute(
                    bobId, "/ip4/203.0.113.55/tcp/9311/p2p/" + bobId.value(), null, "Bob", pool, clockMillis.get()));

            String retryResp = send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"messages.retry\",\"params\":"
                    + "{\"messageId\":\"" + messageId + "\"}}");
            assertThat(retryResp).doesNotContain("\"error\"").contains("\"state\":\"SENT\"");
            assertThat(storage.getMessage(messageId).state()).isEqualTo(DeliveryState.SENT);

            storage.updateDeliveryState(messageId, DeliveryState.DELIVERED);
            String deliveredRetryResp = send("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"messages.retry\",\"params\":"
                    + "{\"messageId\":\"" + messageId + "\"}}");
            assertThat(deliveredRetryResp).contains("\"error\"").contains("DELIVERED");
        }
    }

    @Test
    void messagesHistoryReturnsStoredMessages() {
        storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                "direct-a-b", com.p2pchat.storage.model.ConversationType.DIRECT, "12D3KooWOther", 1L));
        storage.saveMessage(new Message("m-1", "direct-a-b", PeerId.of("12D3KooWOther"), DeviceId.DEFAULT,
                "hlc-1", "text/plain", "hi there".getBytes(StandardCharsets.UTF_8), DeliveryState.DELIVERED, 10L));

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.history\",\"params\":"
                + "{\"conversationId\":\"direct-a-b\"}}");

        assertThat(response).contains("\"content\":\"hi there\"");
    }

    @Test
    void messagesHistoryReportsAnExpiredFailureAfterItsOutboxRowIsGone() {
        storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                "direct-a-b", com.p2pchat.storage.model.ConversationType.DIRECT, "12D3KooWOther", 1L));
        storage.saveMessage(new Message("m-2", "direct-a-b", PeerId.of(OWN_PEER_ID), DeviceId.DEFAULT,
                "hlc-2", "text/plain", "never confirmed".getBytes(StandardCharsets.UTF_8), DeliveryState.FAILED, 10L));

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.history\",\"params\":"
                + "{\"conversationId\":\"direct-a-b\"}}");

        assertThat(response).contains("\"failureReason\":\"EXPIRED\"");
    }

    @Test
    void blockingAContactAlsoCancelsAPausedDownloadAndDropsItsKey() {
        PeerId bob = PeerId.of("12D3KooWBob");
        storage.saveFileMetadata(new com.p2pchat.storage.model.FileTransfer(
                "t-paused", com.p2pchat.model.ConversationIds.direct(PeerId.of(OWN_PEER_ID), bob),
                "f.bin", 10L, "hash", 1024, 1, TransferState.PAUSED, null, 1L, "INCOMING", bob));
        storage.saveTransferKey("t-paused", new byte[32], null);

        send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.block\",\"params\":{\"peerId\":\"12D3KooWBob\"}}");

        assertThat(storage.getTransferState("t-paused")).isEqualTo(TransferState.CANCELLED);
        assertThat(storage.resumableTransfers()).isEmpty();
    }

    @Test
    void contactsListReportsAcceptanceAndAcceptChangesIt() {
        PeerId bob = PeerId.of("12D3KooWBob");
        storage.saveContact(new com.p2pchat.storage.model.Contact(bob, "Bob", false, 1L, null));
        storage.setContactAccepted(bob, false);
        String list = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.list\"}";
        assertThat(send(list)).contains("\"accepted\":false");

        send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"contacts.accept\",\"params\":{\"peerId\":\"12D3KooWBob\"}}");

        assertThat(send(list)).contains("\"accepted\":true");
    }

    // ==================================================================== files.accept

    @Test
    void filesAcceptDelegatesWithoutError() {
        String savePath = tempDir.resolve("incoming.bin").toString().replace("\\", "\\\\");
        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"files.accept\",\"params\":"
                + "{\"transferId\":\"unknown-transfer\",\"savePath\":\"" + savePath + "\"}}");

        // DefaultFileTransferHandler's own already-tested quiet-ignore-on-unknown-id behavior is
        // trusted rather than re-verified here -- this only proves the router delegates cleanly.
        assertThat(response).doesNotContain("\"error\"");
    }

    // ==================================================================== network.*

    @Test
    void networkStatusAggregatesPeerIdDisplayNameAndListenAddresses() {
        identityService.identity = new Identity("app-hex-id", "Alice", new byte[]{9}, 500L);

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"network.status\"}");

        assertThat(response).contains("\"peerId\":\"" + OWN_PEER_ID + "\"");
        assertThat(response).contains("\"displayName\":\"Alice\"");
        assertThat(response).contains("\"relayConnected\":false");
        assertThat(response).contains("\"connectedPeerCount\":0");
        assertThat(response).contains("\"relayState\":\"NONE_CONFIGURED\"");
        assertThat(response).contains("\"activeRelay\":null");
        assertThat(response).contains("\"lastDiscoveryPublishAt\":null");
    }

    @Test
    void networkStatusAndInviteCodeReflectDynamicRelayStatusAndPublishTimestamp() throws Exception {
        identityService.identity = new Identity("app-hex-id", "Alice", new byte[]{9}, 500L);
        String activeRelay = "/ip4/203.0.113.20/tcp/9100/p2p/12D3KooWRelayTwo";
        router.setRelayStatusSupplier(() -> new com.p2pchat.daemon.relay.RelayManager.Status(
                com.p2pchat.daemon.relay.RelayState.FAILED_OVER, activeRelay));
        router.setLastDiscoveryPublishMillisSupplier(() -> 1_700_123_456_000L);
        router.setInviteDiscoveryAddressSupplier(() -> activeRelay);

        String statusResp = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"network.status\"}");
        assertThat(statusResp).contains("\"relayState\":\"FAILED_OVER\"");
        assertThat(statusResp).contains("\"activeRelay\":\"" + activeRelay + "\"");
        assertThat(statusResp).contains("\"lastDiscoveryPublishAt\":1700123456000");

        String inviteResp = send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"identity.inviteCode\"}");
        var parsedInvite = com.p2pchat.daemon.json.JsonCodec.parse(inviteResp);
        String code = ((com.p2pchat.daemon.json.JsonObject) ((com.p2pchat.daemon.json.JsonObject) parsedInvite)
                .get("result")).get("inviteCode").asString();
        assertThat(com.p2pchat.daemon.contact.InviteCodeCodec.decode(code).discoveryAddress())
                .isEqualTo(activeRelay);
    }

    @Test
    void networkConnectedPeersExcludesRoutesWithNoEstablishedSession() {
        routingTable.upsert(new com.p2pchat.storage.model.PeerRoute(
                PeerId.of("12D3KooWNoSession"), null, null, "No Session", null, 1L));

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"network.connectedPeers\"}");

        assertThat(response).isEqualTo("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":[]}");
    }

    @Test
    void networkConnectedPeersIncludesAPeerWithARealEstablishedSession() throws Exception {
        // A real, unilateral PQXDH-style session establishment -- Bob's own store only needs to
        // exist long enough for PreKeyBundleFactory to populate it; nothing here needs Bob to be
        // a running daemon, matching how sendChatMessage's own bundleIfNoSessionYet path works.
        SqliteDatabase bobDatabase = SqliteDatabase.openOrCreate(tempDir.resolve("bob"));
        SqliteSignalProtocolStore bobStore = new SqliteSignalProtocolStore(bobDatabase, IdentityKeyPair.generate(), 2002);
        PreKeyBundle bobBundle = PreKeyBundleFactory.create(bobStore);

        PeerId bobPeerId = PeerId.of("12D3KooWBobSession");
        routingTable.upsert(new com.p2pchat.storage.model.PeerRoute(bobPeerId, null, null, "Bob", null, 1L));

        String conversationId = "direct-" + bobPeerId.value() + "-" + OWN_PEER_ID;
        sessionManager.sendChatMessage(bobPeerId, null, null, bobBundle, conversationId, "hi bob").join();

        String response = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"network.connectedPeers\"}");

        bobDatabase.close();

        assertThat(response).contains("12D3KooWBobSession");
        assertThat(response).contains("\"hasSession\":true");
    }

    // ==================================================================== DaemonEventListener forwarding

    @Test
    void onMessageReceivedBroadcastsAsAPushNotification() {
        List<String> broadcasts = new CopyOnWriteArrayList<>();
        router.attachEventBroadcaster(broadcasts::add);

        Message message = new Message("m-1", "direct-a-b", PeerId.of("12D3KooWSender"), DeviceId.DEFAULT,
                "hlc-1", "text/plain", "hey".getBytes(StandardCharsets.UTF_8), DeliveryState.DELIVERED, 10L);
        router.onMessageReceived(message);

        assertThat(broadcasts).hasSize(1);
        assertThat(broadcasts.get(0)).contains("\"method\":\"event.message.received\"");
        assertThat(broadcasts.get(0)).contains("\"content\":\"hey\"");
    }

    @Test
    void onDeliveryStateChangedBroadcastsAsAPushNotification() {
        List<String> broadcasts = new CopyOnWriteArrayList<>();
        router.attachEventBroadcaster(broadcasts::add);

        router.onDeliveryStateChanged("m-1", DeliveryState.DELIVERED);

        assertThat(broadcasts).hasSize(1);
        assertThat(broadcasts.get(0)).contains("\"method\":\"event.message.deliveryStateChanged\"");
        assertThat(broadcasts.get(0)).contains("\"state\":\"DELIVERED\"");
    }

    @Test
    void onFileOfferReceivedBroadcastsAsAPushNotification() {
        List<String> broadcasts = new CopyOnWriteArrayList<>();
        router.attachEventBroadcaster(broadcasts::add);

        router.onFileOfferReceived("t-1", PeerId.of("12D3KooWSender"), "photo.jpg", 12345L);

        assertThat(broadcasts).hasSize(1);
        assertThat(broadcasts.get(0)).contains("\"method\":\"event.file.offerReceived\"");
        assertThat(broadcasts.get(0)).contains("\"fileName\":\"photo.jpg\"");
    }

    @Test
    void onFileTransferProgressBroadcastsAsAPushNotification() {
        List<String> broadcasts = new CopyOnWriteArrayList<>();
        router.attachEventBroadcaster(broadcasts::add);

        router.onFileTransferProgress("t-1", 1, 2, TransferState.IN_PROGRESS);

        assertThat(broadcasts).hasSize(1);
        assertThat(broadcasts.get(0)).contains("\"method\":\"event.transfer.progress\"");
        assertThat(broadcasts.get(0)).contains("\"chunksReceived\":1");
    }

    @Test
    void onNetworkStatusChangedBroadcastsTheFullAggregatedStatus() {
        List<String> broadcasts = new CopyOnWriteArrayList<>();
        router.attachEventBroadcaster(broadcasts::add);
        identityService.identity = new Identity("app-hex-id", "Alice", new byte[]{9}, 500L);

        router.onNetworkStatusChanged();

        assertThat(broadcasts).hasSize(1);
        assertThat(broadcasts.get(0)).contains("\"method\":\"event.network.statusChanged\"");
        assertThat(broadcasts.get(0)).contains("\"peerId\":\"" + OWN_PEER_ID + "\"");
    }

    @Test
    void noEventsAreBroadcastBeforeAnEventBroadcasterIsAttached() {
        // Must not throw -- a router constructed standalone (e.g. by this very test class before
        // attachEventBroadcaster is called in a given test) is a real, expected state, not a bug.
        router.onNetworkStatusChanged();
    }

    // ==================================================================== F-9 stale-bundle refresh

    @Test
    void messagesSendRefreshesStalePreKeyBundleAndSkipsRefreshOnceSessionExists() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(kp.getPublic().getEncoded());
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        byte[] rawSeed = Arrays.copyOfRange(pkcs8, pkcs8.length - 32, pkcs8.length);
        PeerId bobId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(rawPub));

        try (SqliteDatabase bobDb = SqliteDatabase.openOrCreate(tempDir.resolve("bob-f9"))) {
            var bobStore = new SynchronizedSignalProtocolStore(
                    new SqliteSignalProtocolStore(bobDb, IdentityKeyPair.generate(), 3001));
            AtomicLong bobClock = new AtomicLong(1_000_000L);
            PreKeyManager bobPreKeys = new PreKeyManager(
                    bobStore, bobClock::get, PreKeyManager.DEFAULT_POOL_SIZE,
                    PreKeyManager.DEFAULT_LOW_WATER_MARK, PreKeyManager.DEFAULT_REPLENISH_COOLDOWN,
                    PreKeyManager.DEFAULT_ROTATION_INTERVAL, PreKeyManager.DEFAULT_RETENTION_AGE,
                    new java.util.Random(1));
            byte[] initialPool = bobPreKeys.ensurePoolReadyAndEncode();

            long fetchedAt = 1_000_000L;
            routingTable.upsert(new PeerRoute(
                    bobId, "/ip4/10.0.0.1/tcp/9000/p2p/" + bobId.value(), null, "Bob",
                    initialPool, fetchedAt, 1L, fetchedAt));

            AtomicInteger lookupCalls = new AtomicInteger();
            bobClock.addAndGet(Duration.ofDays(8).toMillis());
            byte[] freshPool = bobPreKeys.ensurePoolReadyAndEncode();
            long staleClock = fetchedAt + Duration.ofMinutes(11).toMillis();
            DiscoveryRecord freshRecord = new DiscoveryRecord(
                    List.of("/ip4/10.0.0.9/tcp/9000/p2p/" + bobId.value()),
                    freshPool, null, staleClock + 60_000, 2L, staleClock);
            byte[] freshWire = DiscoveryRecordCodec.encodeSigned(freshRecord, rawPub, rawSeed);
            discoveryLookup = (addr, peer) -> {
                lookupCalls.incrementAndGet();
                return CompletableFuture.completedFuture(new DiscoveryLookupResult(true, freshWire));
            };

            clockMillis.set(staleClock);
            String conversationId = "direct-" + bobId.value() + "-" + OWN_PEER_ID;
            storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                    conversationId, com.p2pchat.storage.model.ConversationType.DIRECT, bobId.value(), 1L));
            String firstResp = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.send\",\"params\":"
                    + "{\"conversationId\":\"" + conversationId + "\",\"content\":\"hi stale\"}}");

            assertThat(firstResp).doesNotContain("\"error\"").contains("\"messageId\"");
            assertThat(lookupCalls.get()).isEqualTo(1);
            assertThat(sessionManager.hasSession(bobId)).isTrue();
            PeerRoute updated = routingTable.get(bobId);
            assertThat(updated.discoverySequence()).isEqualTo(2L);
            assertThat(updated.bundleFetchedAt()).isEqualTo(staleClock);
            assertThat(updated.preKeyBundle()).isEqualTo(freshPool);

            // Second send after session is established skips discovery lookup even as time advances.
            clockMillis.addAndGet(Duration.ofHours(1).toMillis());
            String secondResp = send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"messages.send\",\"params\":"
                    + "{\"conversationId\":\"" + conversationId + "\",\"content\":\"hi again\"}}");
            assertThat(secondResp).doesNotContain("\"error\"").contains("\"messageId\"");
            assertThat(lookupCalls.get()).isEqualTo(1);
        }
    }

    @Test
    void messagesSendFallsBackToCachedBundleWhenRefreshLookupFailsAndRejectsRollbackSequence() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(kp.getPublic().getEncoded());
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        byte[] rawSeed = Arrays.copyOfRange(pkcs8, pkcs8.length - 32, pkcs8.length);
        PeerId bobId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(rawPub));

        try (SqliteDatabase bobDb = SqliteDatabase.openOrCreate(tempDir.resolve("bob-fallback"))) {
            var bobStore = new SynchronizedSignalProtocolStore(
                    new SqliteSignalProtocolStore(bobDb, IdentityKeyPair.generate(), 3002));
            byte[] cachedPool = new PreKeyManager(bobStore).ensurePoolReadyAndEncode();

            long fetchedAt = 1_000_000L;
            routingTable.upsert(new PeerRoute(
                    bobId, "/ip4/10.0.0.1/tcp/9000/p2p/" + bobId.value(), null, "Bob",
                    cachedPool, fetchedAt, 5L, fetchedAt));

            clockMillis.set(fetchedAt + Duration.ofMinutes(15).toMillis());
            String conversationId = "direct-" + bobId.value() + "-" + OWN_PEER_ID;
            storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                    conversationId, com.p2pchat.storage.model.ConversationType.DIRECT, bobId.value(), 1L));

            // Case A: rolled-back sequence (< 5) is rejected without establishing session or overwriting route.
            DiscoveryRecord rollback = new DiscoveryRecord(
                    List.of("/ip4/10.0.0.99/tcp/9000/p2p/" + bobId.value()),
                    cachedPool, null, clockMillis.get() + 60_000, 3L, fetchedAt);
            byte[] rollbackWire = DiscoveryRecordCodec.encodeSigned(rollback, rawPub, rawSeed);
            discoveryLookup = (addr, peer) -> CompletableFuture.completedFuture(new DiscoveryLookupResult(true, rollbackWire));

            String rollbackResp = send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"messages.send\",\"params\":"
                    + "{\"conversationId\":\"" + conversationId + "\",\"content\":\"should fail\"}}");
            assertThat(rollbackResp).contains("\"error\"").contains("rollback");
            assertThat(sessionManager.hasSession(bobId)).isFalse();
            assertThat(routingTable.get(bobId).discoverySequence()).isEqualTo(5L);

            // Case B: transient lookup failure falls back cleanly to the cached pool and establishes session.
            discoveryLookup = (addr, peer) -> CompletableFuture.failedFuture(new java.io.IOException("relay offline"));
            String fallbackResp = send("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"messages.send\",\"params\":"
                    + "{\"conversationId\":\"" + conversationId + "\",\"content\":\"fallback ok\"}}");
            assertThat(fallbackResp).doesNotContain("\"error\"").contains("\"messageId\"");
            assertThat(sessionManager.hasSession(bobId)).isTrue();
        }
    }

    @Test
    void verifyAndSafetyNumberRpcsPersistVerificationAndProduce60DigitSafetyNumber() {
        PeerId bobId = new PeerId("12D3KooWBobSafetyCheck111111111111111111111111111");
        storage.saveContact(new Contact(bobId, "Bob", false, 1000L));

        String safetyResp = send("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"contacts.safetyNumber\",\"params\":"
                + "{\"peerId\":\"" + bobId.value() + "\"}}");
        assertThat(safetyResp).doesNotContain("\"error\"")
                .contains("\"safetyNumber\"")
                .contains("\"verified\":false");
        var safetyResult = com.p2pchat.daemon.json.JsonCodec.parse(safetyResp).asObject().get("result").asObject();
        assertThat(safetyResult.get("groups").asArray().size()).isEqualTo(12);
        assertThat(safetyResult.get("safetyNumber").asString()).hasSize(71); // 12 * 5 digits + 11 spaces

        String verifyResp = send("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"contacts.verify\",\"params\":"
                + "{\"peerId\":\"" + bobId.value() + "\",\"verified\":true}}");
        assertThat(verifyResp).doesNotContain("\"error\"").contains("\"verified\":true");
        assertThat(storage.getContact(bobId).verified()).isTrue();
    }

    @Test
    void contactsVerifyCreatesVerifiedContactForKnownInboundPeerAndRejectsUnknownPeer() {
        PeerId inboundPeer = new PeerId("12D3KooWInboundRouteOnly111111111111111111111111");
        routingTable.upsert(new PeerRoute(
                inboundPeer, "/ip4/192.168.1.44/tcp/9300/p2p/" + inboundPeer.value(),
                null, "Inbound Alice", null, 2_000L));
        assertThat(storage.getContact(inboundPeer)).isNull();

        String verifyInbound = send("{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"contacts.verify\",\"params\":"
                + "{\"peerId\":\"" + inboundPeer.value() + "\",\"verified\":true}}");
        assertThat(verifyInbound).doesNotContain("\"error\"")
                .contains("\"verified\":true")
                .contains("\"displayName\":\"Inbound Alice\"");
        assertThat(storage.getContact(inboundPeer)).isNotNull();
        assertThat(storage.getContact(inboundPeer).verified()).isTrue();

        PeerId unknownPeer = new PeerId("12D3KooWCompletelyUnknown11111111111111111111111");
        String verifyUnknown = send("{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"contacts.verify\",\"params\":"
                + "{\"peerId\":\"" + unknownPeer.value() + "\",\"verified\":true}}");
        assertThat(verifyUnknown).contains("\"code\":-32007");
    }

    @Test
    void identitySetHandleReturnsRelayUnavailableWhenLookupFailsWithoutPersistingHandle() {
        identityService.createIdentity("Alice");
        router.setInviteDiscoveryAddressSupplier(() -> "/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWRelayDown");
        discoveryLookup = (addr, target) -> CompletableFuture.failedFuture(new java.io.IOException("relay unreachable"));

        String resp = send("{\"jsonrpc\":\"2.0\",\"id\":22,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@alice\"}}");
        assertThat(resp).contains("\"error\"").contains("\"code\":-32001");
        assertThat(storage.getDaemonState("identity.handle")).isNull();
    }

    @Test
    void messagesSendRejectsContentExceedingMaxContentBytes() {
        PeerId bobId = new PeerId("12D3KooWBobLargeMsg1111111111111111111111111111");
        String conversationId = "direct-" + bobId.value() + "-" + OWN_PEER_ID;
        storage.saveConversation(new com.p2pchat.storage.model.Conversation(
                conversationId, com.p2pchat.storage.model.ConversationType.DIRECT, bobId.value(), 1L));
        String oversized = "a".repeat(com.p2pchat.messaging.wire.ChatMessagePayload.MAX_CONTENT_BYTES + 1);

        String resp = send("{\"jsonrpc\":\"2.0\",\"id\":23,\"method\":\"messages.send\",\"params\":"
                + "{\"conversationId\":\"" + conversationId + "\",\"content\":\"" + oversized + "\"}}");
        assertThat(resp).contains("\"error\"").contains("\"code\":-32602");
        assertThat(storage.queryMessagesBefore(conversationId, null, 10).messages()).isEmpty();
    }

    @Test
    void identityCreateRollsBackPartialIdentityFilesWhenInitializerFails() throws Exception {
        Path freshDir = java.nio.file.Files.createDirectory(tempDir.resolve("rollback-init"));
        var realIdentity = new com.p2pchat.identity.JavaIdentityService(freshDir);
        AtomicInteger attempts = new AtomicInteger();
        JsonRpcRouter uninitRouter = JsonRpcRouter.uninitialized(realIdentity, freshDir, identity -> {
            if (attempts.incrementAndGet() == 1) {
                throw new java.io.IOException("port 9300 already in use");
            }
            byte[] raw = Ed25519RecordKeys.rawPublicKeyFromX509(identity.publicKey());
            return PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(raw));
        });

        String firstAttempt = uninitRouter.handle(
                "{\"jsonrpc\":\"2.0\",\"id\":30,\"method\":\"identity.create\",\"params\":{\"displayName\":\"Alice\"}}").join();
        assertThat(firstAttempt).contains("\"error\"").contains("port 9300 already in use");
        assertThat(realIdentity.hasIdentity()).isFalse();
        assertThat(java.nio.file.Files.exists(freshDir.resolve("identity.pub"))).isFalse();
        assertThat(java.nio.file.Files.exists(freshDir.resolve("identity.key"))).isFalse();
        assertThat(java.nio.file.Files.exists(freshDir.resolve("identity.meta"))).isFalse();
        assertThat(java.nio.file.Files.exists(freshDir.resolve("vault.master"))).isFalse();
        assertThat(uninitRouter.lifecycleState()).isEqualTo(DaemonLifecycleState.UNINITIALIZED);

        String secondAttempt = uninitRouter.handle(
                "{\"jsonrpc\":\"2.0\",\"id\":31,\"method\":\"identity.create\",\"params\":{\"displayName\":\"Alice\"}}").join();
        assertThat(secondAttempt).doesNotContain("\"error\"").contains("\"displayName\":\"Alice\"");
        assertThat(realIdentity.hasIdentity()).isTrue();
        assertThat(uninitRouter.lifecycleState()).isEqualTo(DaemonLifecycleState.READY);
    }

    // ==================================================================== test doubles

    private static final class FakeIdentityService implements IdentityService {
        Identity identity;
        boolean throwNotFound = false;
        boolean createCalled = false;
        RuntimeException createThrows = null;

        @Override
        public Identity createIdentity(String displayName) {
            createCalled = true;
            if (createThrows != null) {
                throw createThrows;
            }
            identity = new Identity("app-hex-id", displayName, new byte[]{1}, 999L);
            return identity;
        }

        @Override
        public Identity loadIdentity() throws IdentityNotFoundException {
            if (throwNotFound || identity == null) {
                throw new IdentityNotFoundException("no identity in this fake");
            }
            return identity;
        }

        @Override
        public boolean hasIdentity() {
            return identity != null;
        }

        @Override
        public byte[] rawPrivateKeySeed() {
            return new byte[32];
        }
    }

    /**
     * See class Javadoc — only {@link #start(int, byte[], OnEnvelopeMessage)}, {@link
     * #listenAddresses()}, and the timed {@link #sendEnvelope(String, byte[], long)} are actually
     * exercised by this test class; every other method throws, matching {@code
     * FakeNetworkForSessionTest}'s own established precedent for exactly this situation.
     */
    private static final class FakeNetwork implements PeerNetworkService {
        private final String[] fixedListenAddresses;
        private final List<String> sentTo = new CopyOnWriteArrayList<>();

        FakeNetwork(String[] fixedListenAddresses) {
            this.fixedListenAddresses = fixedListenAddresses;
        }

        @Override
        public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) {
            // no-op -- this test never needs a real inbound path; event forwarding is tested by
            // calling JsonRpcRouter's own DaemonEventListener methods directly instead.
        }

        @Override
        public void stop() {
        }

        @Override
        public String[] listenAddresses() {
            return fixedListenAddresses;
        }

        @Override
        public long pingPeer(String multiaddr) {
            throw new UnsupportedOperationException("not exercised by JsonRpcRouterTest");
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data) {
            sentTo.add(multiaddr);
        }

        @Override
        public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage,
                           RelayEventHandler relayEventHandler) {
            throw new UnsupportedOperationException("not exercised by JsonRpcRouterTest");
        }

        @Override
        public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) {
            throw new UnsupportedOperationException("not exercised by JsonRpcRouterTest");
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) {
            sentTo.add(multiaddr);
        }

        @Override
        public DiscoveryController connectToDiscovery(String discoveryMultiaddr) {
            throw new UnsupportedOperationException("not exercised by JsonRpcRouterTest");
        }

        @Override
        public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage,
                           RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) {
            throw new UnsupportedOperationException("not exercised by JsonRpcRouterTest");
        }
    }
}
