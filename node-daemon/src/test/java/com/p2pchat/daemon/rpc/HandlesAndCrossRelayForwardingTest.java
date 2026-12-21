package com.p2pchat.daemon.rpc;

import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.ForwardingDaemonEventListener;
import com.p2pchat.daemon.session.OutboxWorker;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.discovery.DiscoveryHandles;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.ForeignRelayPool;
import com.p2pchat.network.OnEnvelopeMessage;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.relay.DiscoveryRegistry;
import com.p2pchat.relay.EnqueueResult;
import com.p2pchat.relay.RelayRegistry;
import com.p2pchat.relay.RelaySpool;
import com.p2pchat.relay.SpooledMessage;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.model.DeliveryState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

class HandlesAndCrossRelayForwardingTest {

    @TempDir
    Path tempDir;

    private final Map<String, InMemoryRelayHub> relays = new ConcurrentHashMap<>();
    private final List<AutoCloseable> cleanup = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (int i = cleanup.size() - 1; i >= 0; i--) {
            cleanup.get(i).close();
        }
    }

    @Test
    void addsContactByHandleDeepLinkAcrossDistinctRelaysAndDeliversBidirectionallyWithoutDirectPath()
            throws Exception {
        String relayAAddr = "/ip4/198.51.100.10/tcp/9100/p2p/12D3KooWRelayServerA";
        String relayBAddr = "/ip4/198.51.100.20/tcp/9100/p2p/12D3KooWRelayServerB";
        InMemoryRelayHub relayA = new InMemoryRelayHub(relayAAddr, PeerId.of("12D3KooWRelayServerA"));
        InMemoryRelayHub relayB = new InMemoryRelayHub(relayBAddr, PeerId.of("12D3KooWRelayServerB"));
        relays.put(relayAAddr, relayA);
        relays.put(relayBAddr, relayB);
        cleanup.add(relayA.discovery::close);
        cleanup.add(relayB.discovery::close);

        // Alice is homed ONLY on Relay A; Bob is homed ONLY on Relay B; direct dials always fail (symmetric NATs)!
        NatIsolatedDaemon alice = new NatIsolatedDaemon("alice", "Alice", relayAAddr);
        NatIsolatedDaemon bob = new NatIsolatedDaemon("bob", "Bob", relayBAddr);
        NatIsolatedDaemon squatterOnA = new NatIsolatedDaemon("squatter", "Mallory", relayAAddr);

        // Alice claims @alice on Relay A
        String setAlice = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@Alice\"}}");
        assertThat(setAlice).contains("\"handle\":\"@alice\"");

        // Squatter on Relay A trying to claim @alice gets HANDLE_TAKEN (-32012)
        String collision = squatterOnA.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@alice\"}}");
        assertThat(collision).contains("\"code\":-32012");

        // Bob claims @bob on Relay B
        String setBob = bob.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@bob\"}}");
        assertThat(setBob).contains("\"handle\":\"@bob\"");

        // Alice resolves @bob on Relay B and adds Bob using a clean p2pchat://u/bob?d=<RelayB> link!
        String resolveBob = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"contacts.resolveHandle\",\"params\":{\"handle\":\"@bob\",\"discoveryAddress\":\""
                        + relayBAddr + "\"}}");
        assertThat(resolveBob).contains("\"found\":true").contains(bob.peerId.value()).contains("\"displayName\":\"Bob\"");

        String deepLink = "p2pchat://u/bob?d=" + URLEncoder.encode(relayBAddr, StandardCharsets.UTF_8);
        String addBob = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\""
                        + deepLink + "\"}}");
        assertThat(addBob).contains("\"displayName\":\"Bob\"");

        // Bob also adds Alice by @alice@<RelayA> so Bob knows Alice's home relay A for delivery receipts & replies
        String addAliceOnBob = bob.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\"@alice@"
                        + relayAAddr + "\"}}");
        assertThat(addAliceOnBob).contains("\"displayName\":\"Alice\"");

        // Alice sends a message to Bob: direct fails -> ForeignRelayPool forwards via Bob's foreign Relay B!
        String convId = ConversationIds.direct(alice.peerId, bob.peerId);
        String sendResp = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"Cross-relay hello via @bob!\"}}");
        assertThat(sendResp).contains("\"state\":\"SENT\"");

        // Bob receives the decrypted message from Relay B AND sends his delivery receipt back via Alice's Relay A!
        awaitCondition(() -> !bob.storage.queryMessagesBefore(convId, null, 10).messages().isEmpty());
        assertThat(new String(bob.storage.queryMessagesBefore(convId, null, 10).messages().get(0).plaintext(),
                StandardCharsets.UTF_8)).isEqualTo("Cross-relay hello via @bob!");

        awaitCondition(() -> alice.storage.queryMessagesBefore(convId, null, 10).messages().get(0).state()
                == DeliveryState.DELIVERED);
    }

    /** Offline spooling is out of scope here: both peers stay online, so nothing is ever queued. */
    private static final class NoopRelaySpool implements RelaySpool {
        @Override
        public CompletableFuture<EnqueueResult> enqueue(String targetPeerId, String senderPeerId, byte[] payload) {
            return CompletableFuture.completedFuture(EnqueueResult.REJECTED_QUOTA_EXCEEDED);
        }

        @Override
        public CompletableFuture<List<SpooledMessage>> fetchForTarget(String targetPeerId) {
            return CompletableFuture.completedFuture(List.of());
        }

        @Override
        public CompletableFuture<Void> delete(long id) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Integer> purgeExpired(java.time.Instant now) {
            return CompletableFuture.completedFuture(0);
        }
    }

    private static final class InMemoryRelayHub {
        final String multiaddr;
        final PeerId relayPeerId;
        final RelayRegistry relay = new RelayRegistry(new NoopRelaySpool());
        final DiscoveryRegistry discovery = new DiscoveryRegistry();

        InMemoryRelayHub(String multiaddr, PeerId relayPeerId) {
            this.multiaddr = multiaddr;
            this.relayPeerId = relayPeerId;
        }
    }

    private final class NatIsolatedDaemon {
        final Path dir;
        final JavaIdentityService idService;
        final Identity identity;
        final byte[] seed;
        final byte[] rawPub;
        final PeerId peerId;
        final String ownListenAddr;
        final String homeRelayAddr;
        final SqliteDatabase db;
        final SqliteStorageService storage;
        final PeerRoutingTable routing;
        final SynchronizedSignalProtocolStore signalStore;
        final PreKeyManager preKeyManager;
        final SessionManager sessionManager;
        final ForeignRelayPool foreignRelayPool;
        final JsonRpcRouter router;

        NatIsolatedDaemon(String folder, String displayName, String homeRelayAddr) throws Exception {
            this.dir = tempDir.resolve(folder);
            this.homeRelayAddr = homeRelayAddr;
            this.idService = new JavaIdentityService(dir);
            this.identity = idService.createIdentity(displayName);
            this.seed = idService.rawPrivateKeySeed();
            this.rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(identity.publicKey());
            this.peerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(rawPub));
            this.ownListenAddr = "/ip4/203.0.113.99/tcp/9300/p2p/" + peerId.value();

            this.db = SqliteDatabase.openOrCreate(dir);
            cleanup.add(db);
            this.storage = new SqliteStorageService(db);
            this.routing = new PeerRoutingTable(storage);
            this.signalStore = new SynchronizedSignalProtocolStore(
                    new SqliteSignalProtocolStore(db, IdentityKeyPair.generate(), 3001));
            this.preKeyManager = new PreKeyManager(signalStore);

            PeerNetworkService net = new PeerNetworkService() {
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
                    return new String[]{ownListenAddr};
                }

                @Override
                public long pingPeer(String multiaddr) {
                    throw new IllegalStateException("Symmetric NAT: ping blocked");
                }

                @Override
                public void sendEnvelope(String targetMultiaddr, byte[] envelopeBytes) {
                    // Direct dials ALWAYS fail (both peers behind symmetric NATs)
                    throw new IllegalStateException("Symmetric NAT: direct dial blocked to " + targetMultiaddr);
                }

                @Override
                public void sendEnvelope(String targetMultiaddr, byte[] envelopeBytes, long timeoutMillis) {
                    sendEnvelope(targetMultiaddr, envelopeBytes);
                }

                @Override
                public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler clientHandler) {
                    InMemoryRelayHub hub = relays.get(relayMultiaddr);
                    if (hub == null) {
                        throw new IllegalStateException("Unknown relay: " + relayMultiaddr);
                    }
                    final RelayController[] serverSideRef = new RelayController[1];
                    RelayController toClient = new RelayController() {
                        @Override
                        public void send(RelayFrame frame) {
                            clientHandler.onFrame(hub.relayPeerId, frame);
                        }

                        @Override
                        public void close() {
                            clientHandler.onDisconnected(hub.relayPeerId, this);
                        }
                    };
                    serverSideRef[0] = toClient;
                    RelayController fromClient = new RelayController() {
                        @Override
                        public void send(RelayFrame frame) {
                            hub.relay.onFrame(peerId, frame);
                        }

                        @Override
                        public void close() {
                            hub.relay.onDisconnected(peerId, serverSideRef[0]);
                        }
                    };
                    hub.relay.onConnected(peerId, toClient);
                    clientHandler.onConnected(hub.relayPeerId, fromClient);
                    return fromClient;
                }

                @Override
                public DiscoveryController connectToDiscovery(String discoveryMultiaddr) {
                    throw new UnsupportedOperationException();
                }
            };

            ForwardingDaemonEventListener listener = new ForwardingDaemonEventListener();
            DefaultFileTransferHandler ft = new DefaultFileTransferHandler(storage, listener);
            this.sessionManager = new SessionManager(net, storage, signalStore, ft, listener);
            this.sessionManager.start(0, seed, homeRelayAddr);
            this.sessionManager.setRouteLookup(routing::get);
            cleanup.add(sessionManager::close);

            this.foreignRelayPool = new ForeignRelayPool(
                    net, sessionManager::handleStoredAck, sessionManager::handleForeignRelayDeliveredFrame);
            this.sessionManager.setForeignRelayPool(foreignRelayPool);
            cleanup.add(foreignRelayPool);

            ContactService cs = ContactService.withDynamicRelay(
                    (discoveryAddr, targetQuery) -> {
                        InMemoryRelayHub hub = relays.get(discoveryAddr);
                        if (hub == null) {
                            return CompletableFuture.failedFuture(new IllegalStateException("No relay " + discoveryAddr));
                        }
                        byte[] found = hub.discovery.onLookup(targetQuery);
                        return CompletableFuture.completedFuture(new DiscoveryLookupResult(found != null, found));
                    },
                    storage,
                    routing,
                    () -> homeRelayAddr,
                    Duration.ofSeconds(2),
                    System::currentTimeMillis);
            cs.setOwnPeerId(peerId);
            cleanup.add(cs);

            OutboxWorker outbox = new OutboxWorker(storage, sessionManager, routing, listener, cs::refreshRoute, s -> { });
            cleanup.add(outbox);

            this.router = new JsonRpcRouter(idService, dir, sessionManager, net, storage, routing, cs);
            this.router.setInviteDiscoveryAddressSupplier(() -> homeRelayAddr);
            this.router.setOutboxWorker(outbox);
            this.router.setDiscoveryRepublishTrigger(this::publishRecordToHomeRelay);
            listener.setDelegate(router);

            awaitCondition(sessionManager::isRelayConnected);
            publishRecordToHomeRelay();
        }

        void publishRecordToHomeRelay() {
            InMemoryRelayHub hub = relays.get(homeRelayAddr);
            byte[] poolBytes = preKeyManager.ensurePoolReadyAndEncode();
            long seq = storage.nextDaemonSequence("discovery.sequence");
            long now = System.currentTimeMillis();
            DiscoveryRecord rec = new DiscoveryRecord(
                    List.of(ownListenAddr), poolBytes, homeRelayAddr, now + 3_600_000L, seq, now);
            String localHandle = DiscoveryHandles.normalizeOrNull(storage.getDaemonState("identity.handle"));
            byte[] signed = DiscoveryRecordCodec.encodeSigned(
                    rec, rawPub, seed, DiscoveryHandles.buildExtensions(localHandle, identity.displayName()));
            hub.discovery.onPublish(peerId, signed);
        }

        String rpc(String requestJson) {
            return router.handle(requestJson).join();
        }
    }

    private static void awaitCondition(BooleanCheck check) throws Exception {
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
