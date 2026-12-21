package com.p2pchat.daemon.rpc;

import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.session.DaemonEventListener;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.daemon.ws.DaemonWebSocketServer;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.IdentityNotFoundException;
import com.p2pchat.identity.IdentityService;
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
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.PeerRoute;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-12 / DR-6 latency & isolation test:
 * <ul>
 *   <li>A {@code files.send} hashing a {@code >= 1 GiB} file on WebSocket client A must not stall an
 *       unrelated {@code network.status} call on WebSocket client B past a tight 250 ms bound.
 *   <li>Discovery lookup verification/storage callbacks run on {@code contact-lookup-worker}, never
 *       on the libp2p/network callback thread that completed the future.
 * </ul>
 */
class F12ExecutorIsolationLatencyTest {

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
    void f12OneGigabyteFileSendDoesNotStallUnrelatedNetworkStatusBeyond250Ms() throws Exception {
        // Create a real >= 1 GiB file (sparse when supported so disk usage stays negligible while
        // FileChunker.sha256HexOfFile streams the full >1 GiB through SHA-256).
        Path oneGibFile = tempDir.resolve("large-1gib.bin");
        long oneGibPlus = 1L * 1024 * 1024 * 1024 + 4096;
        try (FileChannel channel = openSparseOrStandard(oneGibFile)) {
            channel.position(oneGibPlus - 1);
            channel.write(ByteBuffer.wrap(new byte[]{0x7f}));
        }

        SqliteDatabase db = SqliteDatabase.openOrCreate(tempDir.resolve("node"));
        closeables.add(db);
        SqliteStorageService storage = new SqliteStorageService(db);
        PeerRoutingTable routingTable = new PeerRoutingTable(storage);
        var signalStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(db, IdentityKeyPair.generate(), 7001));

        String ownPeerId = "12D3KooWF12Node11111111111111111111111111";
        PeerNetworkService fakeNet = new MinimalNetwork("/ip4/203.0.113.1/tcp/9300/p2p/" + ownPeerId);
        SessionManager sessionManager = new SessionManager(
                fakeNet, storage, signalStore, new DefaultFileTransferHandler(storage, DaemonEventListener.NONE));
        sessionManager.start(0, new byte[32]);
        closeables.add(sessionManager);

        PeerId bobId = PeerId.of("12D3KooWF12Bob111111111111111111111111111");
        try (SqliteDatabase bobDb = SqliteDatabase.openOrCreate(tempDir.resolve("bob"))) {
            var bobStore = new SynchronizedSignalProtocolStore(
                    new SqliteSignalProtocolStore(bobDb, IdentityKeyPair.generate(), 7002));
            byte[] bobPool = new PreKeyManager(bobStore).ensurePoolReadyAndEncode();
            routingTable.upsert(new PeerRoute(
                    bobId, "/ip4/203.0.113.2/tcp/9301/p2p/" + bobId.value(), null, "Bob", bobPool, 100L));
        }
        storage.saveConversation(new Conversation("conv-1gib", ConversationType.DIRECT, bobId.value(), 1L));

        IdentityService identityService = new StaticIdentityService();
        ContactService contactService = new ContactService(
                (d, p) -> CompletableFuture.completedFuture(new DiscoveryLookupResult(false, null)),
                storage, routingTable, null);
        closeables.add(contactService);

        JsonRpcRouter router = new JsonRpcRouter(
                identityService, tempDir, sessionManager, fakeNet, storage, routingTable, contactService);
        DaemonWebSocketServer server = new DaemonWebSocketServer("/v1", router, Set.of(), "test-token-f12");
        router.attachEventBroadcaster(server::broadcast);
        server.start(0);
        closeables.add(server);
        int port = server.boundPort();

        HttpClient http = HttpClient.newHttpClient();
        WsRpcClient clientA = connect(http, port);
        WsRpcClient clientB = connect(http, port);
        closeables.add(clientA);
        closeables.add(clientB);

        // Fire 1 GiB files.send asynchronously on client A.
        String escapedPath = oneGibFile.toString().replace("\\", "\\\\");
        CompletableFuture<String> fileFuture = clientA.callAsync(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"files.send\",\"params\":"
                        + "{\"conversationId\":\"conv-1gib\",\"filePath\":\"" + escapedPath + "\"}}");

        // Immediately query network.status on independent client B and measure turnaround latency.
        long startNs = System.nanoTime();
        String statusResp = clientB.callAsync("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"network.status\"}")
                .get(5, TimeUnit.SECONDS);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

        assertThat(statusResp).contains("\"peerId\":\"" + ownPeerId + "\"");
        assertThat(elapsedMs).isLessThan(250L);

        String fileResp = fileFuture.get(30, TimeUnit.SECONDS);
        assertThat(fileResp).doesNotContain("\"error\"").contains("\"transferId\"");
    }

    @Test
    void f12ContactServiceOffloadsLookupStorageWritesFromCallerThread() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(kp.getPublic().getEncoded());
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        byte[] seed = Arrays.copyOfRange(pkcs8, pkcs8.length - 32, pkcs8.length);
        PeerId peerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(rawPub));
        DiscoveryRecord rec = new DiscoveryRecord(
                List.of("/ip4/203.0.113.50/tcp/9300/p2p/" + peerId.value()),
                null, null, System.currentTimeMillis() + 60_000L, 1L, System.currentTimeMillis());
        byte[] wire = DiscoveryRecordCodec.encodeSigned(rec, rawPub, seed);

        SqliteDatabase db = SqliteDatabase.openOrCreate(tempDir.resolve("contact-offload"));
        closeables.add(db);
        SqliteStorageService realStorage = new SqliteStorageService(db);
        AtomicReference<String> storageThreadName = new AtomicReference<>();
        StorageService trackingStorage = (StorageService) Proxy.newProxyInstance(
                StorageService.class.getClassLoader(),
                new Class<?>[]{StorageService.class},
                (proxy, method, args) -> {
                    if ("saveContact".equals(method.getName())) {
                        storageThreadName.set(Thread.currentThread().getName());
                    }
                    return method.invoke(realStorage, args);
                });
        ContactService service = new ContactService(
                (addr, target) -> CompletableFuture.supplyAsync(() -> new DiscoveryLookupResult(true, wire),
                        r -> {
                            Thread netThread = new Thread(r, "simulated-libp2p-io-thread");
                            netThread.start();
                        }),
                trackingStorage,
                new PeerRoutingTable(trackingStorage),
                "/ip4/203.0.113.99/tcp/9100/p2p/12D3KooWDisc",
                Duration.ofSeconds(5),
                System::currentTimeMillis);
        closeables.add(service);

        String invite = com.p2pchat.daemon.contact.InviteCodeCodec.encode(
                new com.p2pchat.daemon.contact.InviteCode(peerId, null, "Bob"));
        service.addContact(invite).get(5, TimeUnit.SECONDS);

        assertThat(storageThreadName.get())
                .startsWith("contact-lookup-worker")
                .isNotEqualTo("simulated-libp2p-io-thread");
    }

    private static FileChannel openSparseOrStandard(Path path) throws Exception {
        try {
            return FileChannel.open(path,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SPARSE);
        } catch (UnsupportedOperationException e) {
            return FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }
    }

    private static WsRpcClient connect(HttpClient http, int port) throws Exception {
        WsRpcClient client = new WsRpcClient();
        client.ws = http.newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/v1?token=test-token-f12"), client)
                .get(5, TimeUnit.SECONDS);
        return client;
    }

    private static final class WsRpcClient implements WebSocket.Listener, AutoCloseable {
        volatile WebSocket ws;
        private final StringBuilder buf = new StringBuilder();
        private final List<CompletableFuture<String>> waiters = new CopyOnWriteArrayList<>();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String msg = buf.toString();
                buf.setLength(0);
                if (!msg.contains("\"method\":\"event.") && !waiters.isEmpty()) {
                    waiters.remove(0).complete(msg);
                }
            }
            webSocket.request(1);
            return null;
        }

        CompletableFuture<String> callAsync(String json) {
            CompletableFuture<String> fut = new CompletableFuture<>();
            waiters.add(fut);
            ws.sendText(json, true);
            return fut;
        }

        @Override
        public void close() {
            if (ws != null) {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
            }
        }
    }

    private static final class StaticIdentityService implements IdentityService {
        private final Identity id = new Identity("hex", "Alice", new byte[]{1}, 100L);
        @Override public Identity createIdentity(String displayName) { return id; }
        @Override public Identity loadIdentity() throws IdentityNotFoundException { return id; }
        @Override public boolean hasIdentity() { return true; }
        @Override public byte[] rawPrivateKeySeed() { return new byte[32]; }
    }

    private static final class MinimalNetwork implements PeerNetworkService {
        private final String listenAddr;
        MinimalNetwork(String listenAddr) { this.listenAddr = listenAddr; }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) { }
        @Override public void stop() { }
        @Override public String[] listenAddresses() { return new String[]{listenAddr}; }
        @Override public long pingPeer(String multiaddr) { return 0; }
        @Override public void sendEnvelope(String multiaddr, byte[] data) { }
        @Override public void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) { }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler) { }
        @Override public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) { throw new UnsupportedOperationException(); }
        @Override public DiscoveryController connectToDiscovery(String discoveryMultiaddr) { throw new UnsupportedOperationException(); }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) { }
    }
}
