package com.p2pchat.daemon;

import com.p2pchat.daemon.config.ConfigLoader;
import com.p2pchat.daemon.config.DaemonConfig;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.contact.InviteCode;
import com.p2pchat.daemon.contact.InviteCodeCodec;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.json.JsonCodec;
import com.p2pchat.daemon.json.JsonObject;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.rpc.DaemonLifecycleState;
import com.p2pchat.daemon.rpc.JsonRpcRouter;
import com.p2pchat.daemon.session.DaemonEventListener;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.IdentityService;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.messaging.HlcTimestamp;
import com.p2pchat.messaging.HybridLogicalClock;
import com.p2pchat.model.DeviceId;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.OnEnvelopeMessage;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.PeerRoute;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SignalProtocolAddress;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies Step 4 RPC & lifecycle contracts (F-11a..f and D-6 /health):
 * <ul>
 *   <li>F-11a: fresh data dir boots {@code UNINITIALIZED}, rejects operational RPCs with
 *       {@code NOT_INITIALIZED}, and transitions live to {@code READY} on {@code identity.create}.
 *   <li>F-11d & D-6: {@code GET /health} responds 200 JSON without auth token; allowed Origins connect
 *       while disallowed Origins get HTTP 403.
 *   <li>F-11b: {@code contacts.add} persists a {@code DIRECT} conversation and returns
 *       {@code conversationId}; sends resolve peers purely from storage.
 *   <li>F-11c: {@code messages.history} fetches newest ascending page with {@code nextBefore} paging.
 *   <li>F-11e: {@code network.connectedPeers} includes honest {@code pathStatus} and {@code connected}.
 *   <li>F-11f: {@code messages.send} returns {@code {messageId, state}}, {@code files.send} returns
 *       {@code NO_SESSION} with zero transfer leak, {@code messages.markRead} marks read and sends
 *       {@code ReadReceiptPayload}, and {@code files.cancel} cancels active transfers.
 * </ul>
 */
class F11LifecycleAndRpcContractTest {

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (int i = closeables.size() - 1; i >= 0; i--) {
            closeables.get(i).close();
        }
    }

    @Test
    void f11aFreshDataDirBootsUninitializedTransitionsToReadyOverLiveWebSocketAndEnforcesOrigin() throws Exception {
        Path freshDir = tempDir.resolve("fresh-daemon");
        int listenPort = freePort();
        int rpcPort = freePort();
        Path tokenFile = freshDir.resolve("rpc-token");
        DaemonConfig config = new DaemonConfig(
                DaemonConfig.CURRENT_CONFIG_VERSION,
                freshDir,
                "Alice",
                listenPort,
                List.of(),
                rpcPort,
                tokenFile,
                Set.of("app://p2p-chat"),
                DaemonConfig.DEFAULT_MAX_ACCEPTED_FILE_SIZE_BYTES,
                DaemonConfig.DEFAULT_RECORD_TTL_HOURS,
                DaemonConfig.DEFAULT_REFRESH_HOURS);

        DaemonMain.RunningDaemon daemon = DaemonMain.startLoaded(
                new ConfigLoader.Loaded(config, freshDir.resolve("config.json"), List.of(), true));
        closeables.add(daemon);

        assertThat(daemon.router().lifecycleState()).isEqualTo(DaemonLifecycleState.UNINITIALIZED);
        String token = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();

        HttpClient http = HttpClient.newHttpClient();
        HttpResponse<String> uninitHealth = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + rpcPort + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(uninitHealth.statusCode()).isEqualTo(200);
        assertThat(uninitHealth.body()).contains("\"UNINITIALIZED\"");

        // F-11d: Disallowed Origin is rejected with 403 even with valid token.
        String rejectedHeaders = rawHttpUpgrade("127.0.0.1", rpcPort, "/v1?token=" + token, "https://evil.example");
        assertThat(rejectedHeaders).startsWith("HTTP/1.1 403");

        // F-11d: Allowed Origin succeeds with 101 Switching Protocols.
        String acceptedHeaders = rawHttpUpgrade("127.0.0.1", rpcPort, "/v1?token=" + token, "app://p2p-chat");
        assertThat(acceptedHeaders).startsWith("HTTP/1.1 101");

        // Live WebSocket client session driving UNINITIALIZED -> READY.
        RpcWsClient ws = connectWs(http, rpcPort, token);
        closeables.add(ws);

        JsonObject uninitStatus = JsonCodec.parse(
                ws.call("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"network.status\"}")).asObject();
        assertThat(uninitStatus.get("result").asObject().get("state").asString()).isEqualTo("UNINITIALIZED");
        assertThat(uninitStatus.get("result").asObject().get("peerId").isNull()).isTrue();

        JsonObject blockedContacts = JsonCodec.parse(
                ws.call("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"contacts.list\"}")).asObject();
        assertThat(blockedContacts.get("error").asObject().get("code").asLong()).isEqualTo(-32008L);

        JsonObject created = JsonCodec.parse(
                ws.call("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"identity.create\",\"params\":{\"displayName\":\"Alice-Fresh\"}}"))
                .asObject();
        assertThat(created.has("result")).isTrue();
        String canonicalPeerId = created.get("result").asObject().get("peerId").asString();
        assertThat(canonicalPeerId).startsWith("12D3Koo");
        assertThat(created.get("result").asObject().get("displayName").asString()).isEqualTo("Alice-Fresh");

        assertThat(daemon.router().lifecycleState()).isEqualTo(DaemonLifecycleState.READY);

        HttpResponse<String> readyHealth = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + rpcPort + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(readyHealth.body()).contains("\"READY\"");

        JsonObject readyStatus = JsonCodec.parse(
                ws.call("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"network.status\"}")).asObject();
        assertThat(readyStatus.get("result").asObject().get("state").asString()).isEqualTo("READY");
        assertThat(readyStatus.get("result").asObject().get("peerId").asString()).isEqualTo(canonicalPeerId);
        assertThat(ws.events.stream().anyMatch(e -> e.contains("\"event.network.statusChanged\""))).isTrue();
    }

    @Test
    void f11bcefFullRpcContractsContactsAddHistoryNoSessionFileMarkReadAndCancel() throws Exception {
        KeyPair aliceKp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] aliceRawPub = Ed25519RecordKeys.rawPublicKeyFromX509(aliceKp.getPublic().getEncoded());
        byte[] alicePkcs8 = aliceKp.getPrivate().getEncoded();
        byte[] aliceSeed = Arrays.copyOfRange(alicePkcs8, alicePkcs8.length - 32, alicePkcs8.length);
        PeerId alicePeerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(aliceRawPub));

        KeyPair bobKp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] bobRawPub = Ed25519RecordKeys.rawPublicKeyFromX509(bobKp.getPublic().getEncoded());
        byte[] bobPkcs8 = bobKp.getPrivate().getEncoded();
        byte[] bobSeed = Arrays.copyOfRange(bobPkcs8, bobPkcs8.length - 32, bobPkcs8.length);
        PeerId bobPeerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(bobRawPub));

        Path aliceDir = tempDir.resolve("alice-rpc");
        Path bobDir = tempDir.resolve("bob-rpc");
        SqliteDatabase aliceDb = SqliteDatabase.openOrCreate(aliceDir);
        SqliteDatabase bobDb = SqliteDatabase.openOrCreate(bobDir);
        closeables.add(aliceDb);
        closeables.add(bobDb);

        SqliteStorageService aliceStorage = new SqliteStorageService(aliceDb);
        SqliteStorageService bobStorage = new SqliteStorageService(bobDb);
        PeerRoutingTable aliceRouting = new PeerRoutingTable(aliceStorage);

        var aliceStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(aliceDb, IdentityKeyPair.generate(), 1101));
        var bobStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(bobDb, IdentityKeyPair.generate(), 1102));

        RecordingNetwork aliceNet = new RecordingNetwork("/ip4/203.0.113.11/tcp/9301/p2p/" + alicePeerId.value());
        RecordingNetwork bobNet = new RecordingNetwork("/ip4/203.0.113.22/tcp/9302/p2p/" + bobPeerId.value());

        List<String> bobReceiptEvents = new CopyOnWriteArrayList<>();
        DefaultFileTransferHandler aliceFiles = new DefaultFileTransferHandler(aliceStorage, DaemonEventListener.NONE);
        DefaultFileTransferHandler bobFiles = new DefaultFileTransferHandler(bobStorage, DaemonEventListener.NONE);
        SessionManager aliceSm = new SessionManager(aliceNet, aliceStorage, aliceStore, aliceFiles);
        SessionManager bobSm = new SessionManager(bobNet, bobStorage, bobStore, bobFiles, new DaemonEventListener() {
            @Override
            public void onDeliveryStateChanged(String messageId, DeliveryState newState, String failureReason) {
                bobReceiptEvents.add(messageId + ":" + newState);
            }
        });
        aliceSm.start(0, aliceSeed);
        bobSm.start(0, bobSeed);
        closeables.add(aliceSm);
        closeables.add(bobSm);

        // First record Bob publishes WITHOUT pre-key bundle so we prove F-11f NO_SESSION + zero leak!
        long now = System.currentTimeMillis();
        DiscoveryRecord bobNoBundleRecord = new DiscoveryRecord(
                List.of(bobNet.listenAddr), null, null, now + 600_000L, 1L, now);
        byte[] bobNoBundleWire = DiscoveryRecordCodec.encodeSigned(bobNoBundleRecord, bobRawPub, bobSeed);

        ContactService contacts = new ContactService(
                (addr, target) -> CompletableFuture.completedFuture(new DiscoveryLookupResult(true, bobNoBundleWire)),
                aliceStorage, aliceRouting, "/ip4/203.0.113.99/tcp/9100/p2p/12D3KooWDisc");
        contacts.setOwnPeerId(alicePeerId);
        closeables.add(contacts);

        IdentityService aliceIdentity = new JavaIdentityService(aliceDir);
        Identity aliceId = aliceIdentity.createIdentity("Alice");
        JsonRpcRouter router = new JsonRpcRouter(
                aliceIdentity, aliceDir, aliceSm, aliceNet, aliceStorage, aliceRouting, contacts);

        // F-11b: contacts.add persists DIRECT conversation and returns conversationId.
        String bobInvite = InviteCodeCodec.encode(new InviteCode(bobPeerId, "/ip4/203.0.113.99/tcp/9100/p2p/12D3KooWDisc", "Bob"));
        JsonObject addResp = JsonCodec.parse(callRouter(router,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\"" + bobInvite + "\"}}")).asObject();
        String convId = addResp.get("result").asObject().get("conversationId").asString();
        assertThat(convId).isNotBlank();
        assertThat(aliceStorage.getConversation(convId)).isNotNull();

        // F-11f: files.send without session and without bundle fails with NO_SESSION (-32009) and leaks NO transfer!
        Path sampleFile = Files.writeString(tempDir.resolve("test-doc.bin"), "hello file transfer");
        JsonObject noSessionFileResp = JsonCodec.parse(callRouter(router,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"files.send\",\"params\":"
                        + "{\"conversationId\":\"" + convId + "\",\"filePath\":\""
                        + sampleFile.toString().replace("\\", "\\\\") + "\"}}")).asObject();
        assertThat(noSessionFileResp.get("error").asObject().get("code").asLong()).isEqualTo(-32009L);
        assertThat(aliceFiles.activeOutgoingTransferCount()).isZero();

        // Now give Bob's route a real PreKeyBundle -> files.send establishes session and succeeds!
        byte[] bobBundlePool = new PreKeyManager(bobStore).ensurePoolReadyAndEncode();
        aliceRouting.upsert(new PeerRoute(bobPeerId, bobNet.listenAddr, null, "Bob", bobBundlePool, System.currentTimeMillis()));
        aliceNet.onSend = (addr, wire) -> bobNet.inboundHandler.onMessage(alicePeerId, wire);

        JsonObject okFileResp = JsonCodec.parse(callRouter(router,
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"files.send\",\"params\":"
                        + "{\"conversationId\":\"" + convId + "\",\"filePath\":\""
                        + sampleFile.toString().replace("\\", "\\\\") + "\"}}")).asObject();
        assertThat(okFileResp.has("result")).isTrue();
        String transferId = okFileResp.get("result").asObject().get("transferId").asString();
        assertThat(aliceSm.hasSession(bobPeerId)).isTrue();
        assertThat(aliceFiles.activeOutgoingTransferCount()).isEqualTo(1);

        // F-11f: files.cancel cleans up outgoing transfer!
        JsonObject cancelResp = JsonCodec.parse(callRouter(router,
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"files.cancel\",\"params\":{\"transferId\":\"" + transferId + "\"}}")).asObject();
        assertThat(cancelResp.get("result").asObject().get("cancelled").asBoolean()).isTrue();
        assertThat(aliceFiles.activeOutgoingTransferCount()).isZero();

        // F-11e: network.connectedPeers reports pathStatus + connected truthfully.
        JsonObject peersResp = JsonCodec.parse(callRouter(router,
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"network.connectedPeers\"}")).asObject();
        JsonObject peerEntry = peersResp.get("result").asArray().get(0).asObject();
        assertThat(peerEntry.get("pathStatus").asString()).isEqualTo("DIRECT");
        assertThat(peerEntry.get("connected").asBoolean()).isTrue();

        // F-11c: messages.send returns {messageId, state} and messages.history returns newest page ascending with nextBefore.
        for (int i = 1; i <= 3; i++) {
            JsonObject sendMsgResp = JsonCodec.parse(callRouter(router,
                    "{\"jsonrpc\":\"2.0\",\"id\":" + (10 + i) + ",\"method\":\"messages.send\",\"params\":"
                            + "{\"conversationId\":\"" + convId + "\",\"content\":\"msg-" + i + "\"}}")).asObject();
            assertThat(sendMsgResp.get("result").asObject().get("state").asString()).isEqualTo("SENT");
        }
        JsonObject hist1 = JsonCodec.parse(callRouter(router,
                "{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"messages.history\",\"params\":"
                        + "{\"conversationId\":\"" + convId + "\",\"limit\":2}}")).asObject().get("result").asObject();
        assertThat(hist1.get("messages").asArray().elements()).hasSize(2);
        assertThat(hist1.get("messages").asArray().get(0).asObject().get("content").asString()).isEqualTo("msg-2");
        assertThat(hist1.get("messages").asArray().get(1).asObject().get("content").asString()).isEqualTo("msg-3");
        String nextBefore = hist1.get("nextBefore").asString();
        assertThat(nextBefore).isNotBlank();

        JsonObject hist2 = JsonCodec.parse(callRouter(router,
                "{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"messages.history\",\"params\":"
                        + "{\"conversationId\":\"" + convId + "\",\"before\":\"" + nextBefore + "\",\"limit\":2}}")).asObject().get("result").asObject();
        assertThat(hist2.get("messages").asArray().elements()).hasSize(1);
        assertThat(hist2.get("messages").asArray().get(0).asObject().get("content").asString()).isEqualTo("msg-1");
        assertThat(hist2.get("nextBefore").isNull()).isTrue();

        // F-11f: Bob's messages.markRead sends a real ReadReceiptPayload -> Alice updates outgoing messages to READ!
        // First wait until Bob persisted Alice's msg-3, then mark Alice's messages in Bob's DB read and send ReadReceipt from Bob -> Alice.
        awaitCondition(() -> bobStorage.queryMessagesBefore(convId, null, 10).messages().size() == 3);
        bobNet.onSend = (addr, wire) -> aliceNet.inboundHandler.onMessage(bobPeerId, wire);
        var markRes = bobSm.markConversationRead(alicePeerId, aliceNet.listenAddr, null, convId, null).get(5, TimeUnit.SECONDS);
        assertThat(markRes.markedCount()).isEqualTo(3);

        awaitCondition(() -> {
            List<Message> aliceMsgs = aliceStorage.queryMessagesBefore(convId, null, 10).messages();
            return aliceMsgs.size() == 3 && aliceMsgs.stream().allMatch(m -> m.state() == DeliveryState.READ);
        });
    }

    private static String callRouter(JsonRpcRouter router, String request) {
        try {
            var method = JsonRpcRouter.class.getDeclaredMethod("handle", String.class);
            method.setAccessible(true);
            @SuppressWarnings("unchecked")
            CompletableFuture<String> fut = (CompletableFuture<String>) method.invoke(router, request);
            return fut.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String rawHttpUpgrade(String host, int port, String uri, String origin) throws Exception {
        try (Socket socket = new Socket(host, port)) {
            socket.setSoTimeout(3000);
            String key = Base64.getEncoder().encodeToString("1234567890123456".getBytes(StandardCharsets.US_ASCII));
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(uri).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append(':').append(port).append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (origin != null) {
                req.append("Origin: ").append(origin).append("\r\n");
            }
            req.append("\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            InputStream in = socket.getInputStream();
            byte[] buf = new byte[2048];
            int n = in.read(buf);
            return new String(buf, 0, Math.max(0, n), StandardCharsets.US_ASCII);
        }
    }

    private static RpcWsClient connectWs(HttpClient http, int port, String token) throws Exception {
        RpcWsClient client = new RpcWsClient();
        WebSocket ws = http.newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/v1?token=" + token), client)
                .get(5, TimeUnit.SECONDS);
        client.ws = ws;
        return client;
    }

    private static void awaitCondition(java.util.function.BooleanSupplier predicate) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (!predicate.getAsBoolean()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("Timed out waiting for condition");
            }
            Thread.sleep(15);
        }
    }

    private static final class RpcWsClient implements WebSocket.Listener, AutoCloseable {
        volatile WebSocket ws;
        final List<String> events = new CopyOnWriteArrayList<>();
        private final StringBuilder partial = new StringBuilder();
        private volatile CompletableFuture<String> pendingResponse;

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                String msg = partial.toString();
                partial.setLength(0);
                if (msg.contains("\"method\":\"event.")) {
                    events.add(msg);
                } else if (pendingResponse != null) {
                    pendingResponse.complete(msg);
                }
            }
            webSocket.request(1);
            return null;
        }

        String call(String json) throws Exception {
            CompletableFuture<String> future = new CompletableFuture<>();
            this.pendingResponse = future;
            ws.sendText(json, true).get(5, TimeUnit.SECONDS);
            return future.get(15, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            if (ws != null) {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            }
        }
    }

    private static final class RecordingNetwork implements PeerNetworkService {
        final String listenAddr;
        volatile OnEnvelopeMessage inboundHandler;
        volatile java.util.function.BiConsumer<String, byte[]> onSend;

        RecordingNetwork(String listenAddr) {
            this.listenAddr = listenAddr;
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) {
            if (onSend != null) {
                onSend.accept(multiaddr, data);
            }
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data) {
            sendEnvelope(multiaddr, data, 5_000L);
        }

        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) {
            this.inboundHandler = onEnvelopeMessage;
        }
        @Override public void stop() { }
        @Override public String[] listenAddresses() { return new String[]{listenAddr}; }
        @Override public long pingPeer(String multiaddr) { return 0; }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler) { }
        @Override public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) { throw new UnsupportedOperationException(); }
        @Override public DiscoveryController connectToDiscovery(String discoveryMultiaddr) { throw new UnsupportedOperationException(); }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) { }
    }
}
