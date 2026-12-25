package com.p2pchat.daemon.rpc;

import com.p2pchat.daemon.DaemonMain;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.discovery.DiscoveryClient;
import com.p2pchat.daemon.discovery.DiscoveryPublisher;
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

    @Test
    void crossRelayFileTransferRoutesChunkRequestsViaForeignRelayAfterSenderForeignPoolCloses() throws Exception {
        String relayAAddr = "/ip4/198.51.100.30/tcp/9100/p2p/12D3KooWRelayFileA";
        String relayBAddr = "/ip4/198.51.100.40/tcp/9100/p2p/12D3KooWRelayFileB";
        InMemoryRelayHub relayA = new InMemoryRelayHub(relayAAddr, PeerId.of("12D3KooWRelayFileA"));
        InMemoryRelayHub relayB = new InMemoryRelayHub(relayBAddr, PeerId.of("12D3KooWRelayFileB"));
        relays.put(relayAAddr, relayA);
        relays.put(relayBAddr, relayB);
        cleanup.add(relayA.discovery::close);
        cleanup.add(relayB.discovery::close);

        NatIsolatedDaemon alice = new NatIsolatedDaemon("ft-alice", "Alice", relayAAddr);
        NatIsolatedDaemon bob = new NatIsolatedDaemon("ft-bob", "Bob", relayBAddr);
        alice.rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@alice\"}}");
        bob.rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@bob\"}}");

        String addBob = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\"@bob@"
                        + relayBAddr + "\"}}");
        assertThat(addBob).contains("\"displayName\":\"Bob\"");
        String addAlice = bob.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\"@alice@"
                        + relayAAddr + "\"}}");
        assertThat(addAlice).contains("\"displayName\":\"Alice\"");

        Path sourceFile = tempDir.resolve("cross-relay.bin");
        byte[] content = "Cross-relay file transfer payload verified end-to-end!".getBytes(StandardCharsets.UTF_8);
        java.nio.file.Files.write(sourceFile, content);

        String convId = ConversationIds.direct(alice.peerId, bob.peerId);
        String sendFileResp = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"files.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"filePath\":\"" + sourceFile.toString().replace("\\", "\\\\") + "\"}}");
        assertThat(sendFileResp).doesNotContain("\"error\"").contains("\"transferId\"");
        String transferId = com.p2pchat.daemon.json.JsonCodec.parse(sendFileResp)
                .asObject().get("result").asObject().get("transferId").asString();

        awaitCondition(() -> bob.storage.getTransferState(transferId)
                == com.p2pchat.storage.model.TransferState.OFFERED);

        // Simulate idle eviction of Alice's foreign relay stream before Bob accepts the offer.
        alice.foreignRelayPool.close();
        alice.foreignRelayPool = new ForeignRelayPool(
                alice.net, alice.sessionManager::handleStoredAck, alice.sessionManager::handleForeignRelayDeliveredFrame);
        alice.sessionManager.setForeignRelayPool(alice.foreignRelayPool);
        cleanup.add(alice.foreignRelayPool);

        Path savePath = tempDir.resolve("bob-received.bin");
        String acceptResp = bob.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"files.accept\",\"params\":{\"transferId\":\""
                        + transferId + "\",\"savePath\":\"" + savePath.toString().replace("\\", "\\\\") + "\"}}");
        assertThat(acceptResp).doesNotContain("\"error\"");

        awaitCondition(() -> bob.storage.getTransferState(transferId)
                == com.p2pchat.storage.model.TransferState.COMPLETED);
        assertThat(java.nio.file.Files.readAllBytes(savePath)).isEqualTo(content);
    }

    @Test
    void daemonWithoutHomeRelayForwardsToForeignRelayViaForeignRelayPool() throws Exception {
        String relayBAddr = "/ip4/198.51.100.50/tcp/9100/p2p/12D3KooWRelayOnlyB";
        InMemoryRelayHub relayB = new InMemoryRelayHub(relayBAddr, PeerId.of("12D3KooWRelayOnlyB"));
        relays.put(relayBAddr, relayB);
        cleanup.add(relayB.discovery::close);

        NatIsolatedDaemon aliceNoHome = new NatIsolatedDaemon("nohome-alice", "Alice", null);
        NatIsolatedDaemon bob = new NatIsolatedDaemon("nohome-bob", "Bob", relayBAddr);
        bob.rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@bob\"}}");

        String addBob = aliceNoHome.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"contacts.add\",\"params\":{\"inviteCode\":\"@bob@"
                        + relayBAddr + "\"}}");
        assertThat(addBob).contains("\"displayName\":\"Bob\"");

        String convId = ConversationIds.direct(aliceNoHome.peerId, bob.peerId);
        String send1 = aliceNoHome.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"First via foreign pool\"}}");
        String send2 = aliceNoHome.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"messages.send\",\"params\":{\"conversationId\":\""
                        + convId + "\",\"content\":\"Second reuses pool\"}}");
        assertThat(send1).contains("\"state\":\"SENT\"");
        assertThat(send2).contains("\"state\":\"SENT\"");

        awaitCondition(() -> bob.storage.queryMessagesBefore(convId, null, 10).messages().size() == 2);
        assertThat(aliceNoHome.relayDialCount.get())
                .as("both sends must reuse the single pooled ForeignRelayPool stream instead of leaking per-send dials")
                .isEqualTo(1);
    }

    @Test
    void hydrateInboundPeerProfilePopulatesHandleAndPreservesCustomRename() throws Exception {
        String relayAddr = "/ip4/198.51.100.60/tcp/9100/p2p/12D3KooWRelayHydrate";
        InMemoryRelayHub relay = new InMemoryRelayHub(relayAddr, PeerId.of("12D3KooWRelayHydrate"));
        relays.put(relayAddr, relay);
        cleanup.add(relay.discovery::close);

        NatIsolatedDaemon alice = new NatIsolatedDaemon("hyd-alice", "Alice", relayAddr);
        NatIsolatedDaemon bob = new NatIsolatedDaemon("hyd-bob", "Bob", relayAddr);
        bob.rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@bob\"}}");

        // Hydrate Bob on Alice purely from Bob's signed discovery record (no contacts.add call).
        var hydrated = alice.contactService.hydrateInboundPeerProfile(bob.peerId, null).get();
        assertThat(hydrated).isNotNull();
        assertThat(hydrated.displayName()).isEqualTo("Bob");
        assertThat(hydrated.handle()).isEqualTo("bob");

        String listJson = alice.rpc("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"contacts.list\"}");
        assertThat(listJson).contains("\"displayName\":\"Bob\"").contains("\"handle\":\"@bob\"");

        // User sets a custom nickname via contacts.rename; subsequent hydration must preserve it.
        String renamed = alice.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"contacts.rename\",\"params\":{\"peerId\":\""
                        + bob.peerId.value() + "\",\"displayName\":\"Bobby\"}}");
        assertThat(renamed).contains("\"displayName\":\"Bobby\"").contains("\"handle\":\"@bob\"");

        var afterRename = alice.contactService.hydrateInboundPeerProfile(bob.peerId, null).get();
        assertThat(afterRename.displayName()).isEqualTo("Bobby");
        assertThat(afterRename.handle()).isEqualTo("bob");
    }

    @Test
    void clamped168HourTtlPublishesAndVerifiesAgainstStrictSevenDayRelayAndRollsBackOnRejection() throws Exception {
        String relayAddr = "/ip4/198.51.100.70/tcp/9100/p2p/12D3KooWRelayStrictTtl";
        long clientNow = System.currentTimeMillis();
        // Simulate the deployed 3d63090 Mumbai relay: exact 7-day cutoff with zero skew headroom,
        // and server clock 5 minutes behind the friend's Windows clock.
        DiscoveryRegistry strictRelayRegistry = new DiscoveryRegistry(
                DiscoveryRegistry.DEFAULT_MAX_RECORD_BYTES,
                DiscoveryRegistry.DEFAULT_MAX_RECORDS,
                DiscoveryRegistry.DEFAULT_MAX_PUBLISHES_PER_WINDOW,
                DiscoveryRegistry.DEFAULT_RATE_WINDOW,
                DiscoveryRegistry.DEFAULT_MAX_RECORD_TTL.minus(DiscoveryRegistry.DEFAULT_CLOCK_SKEW_TOLERANCE),
                () -> clientNow - Duration.ofMinutes(5).toMillis());
        cleanup.add(strictRelayRegistry::close);

        InMemoryRelayHub hub = new InMemoryRelayHub(relayAddr, PeerId.of("12D3KooWRelayStrictTtl"));
        relays.put(relayAddr, hub);
        cleanup.add(hub.discovery::close);

        NatIsolatedDaemon friend = new NatIsolatedDaemon("strict-friend", "Friend", relayAddr);
        Duration clampedTtl = DaemonMain.clampPublishedRecordTtl(Duration.ofHours(168));
        assertThat(clampedTtl).isEqualTo(Duration.ofHours(156));

        java.util.concurrent.atomic.AtomicBoolean dropPublishOnServer = new java.util.concurrent.atomic.AtomicBoolean();
        DiscoveryClient discoveryClient = new DiscoveryClient(
                relayAddr,
                addr -> new DiscoveryController() {
                    @Override
                    public void publish(byte[] payload) {
                        if (!dropPublishOnServer.get()) {
                            strictRelayRegistry.onPublish(friend.peerId, payload);
                        }
                    }

                    @Override
                    public CompletableFuture<DiscoveryLookupResult> lookup(String targetPeerId) {
                        byte[] found = strictRelayRegistry.onLookup(targetPeerId);
                        return CompletableFuture.completedFuture(new DiscoveryLookupResult(found != null, found));
                    }

                    @Override
                    public void close() {
                    }
                },
                Duration.ofSeconds(2),
                Duration.ofSeconds(2));
        cleanup.add(discoveryClient);

        DiscoveryPublisher publisher = new DiscoveryPublisher(
                new DiscoveryPublisher.PublishTarget() {
                    @Override
                    public String targetAddress() {
                        return relayAddr;
                    }

                    @Override
                    public CompletableFuture<Void> publish(byte[] signedRecord) {
                        return discoveryClient.publishAndVerify(signedRecord);
                    }
                },
                () -> {
                    byte[] poolBytes = friend.preKeyManager.ensurePoolReadyAndEncode();
                    long seq = friend.storage.nextDaemonSequence("discovery.sequence");
                    long now = System.currentTimeMillis();
                    DiscoveryRecord rec = new DiscoveryRecord(
                            List.of(friend.ownListenAddr), poolBytes, relayAddr,
                            now + clampedTtl.toMillis(), seq, now);
                    String localHandle = DiscoveryHandles.normalizeOrNull(friend.storage.getDaemonState("identity.handle"));
                    return DiscoveryRecordCodec.encodeSigned(
                            rec, friend.rawPub, friend.seed,
                            DiscoveryHandles.buildExtensions(localHandle, friend.identity.displayName()));
                },
                Duration.ofHours(6),
                Duration.ofMillis(50),
                Duration.ofMillis(200),
                msg -> { },
                () -> { });
        cleanup.add(publisher);

        friend.router.setDiscoveryPublishAction(publisher::publishNow);

        // First: clamped 168h -> 156h publishes, verifies via FIFO lookup, and resolves cleanly.
        String okResp = friend.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@friend_handle\"}}");
        assertThat(okResp).doesNotContain("\"error\"").contains("\"handle\":\"@friend_handle\"");
        assertThat(friend.storage.getDaemonState("identity.handle")).isEqualTo("friend_handle");
        assertThat(strictRelayRegistry.onLookup("@friend_handle")).isNotNull();

        // Second: when the discovery server drops/rejects a publish, identity.setHandle fails
        // and rolls back local identity.handle to the previous verified handle.
        dropPublishOnServer.set(true);
        String failedResp = friend.rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"identity.setHandle\",\"params\":{\"handle\":\"@new_unverified\"}}");
        assertThat(failedResp).contains("\"code\":-32001");
        assertThat(friend.storage.getDaemonState("identity.handle")).isEqualTo("friend_handle");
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
        final PeerNetworkService net;
        final SessionManager sessionManager;
        ForeignRelayPool foreignRelayPool;
        final ContactService contactService;
        final JsonRpcRouter router;
        final java.util.concurrent.atomic.AtomicInteger relayDialCount = new java.util.concurrent.atomic.AtomicInteger();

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

            this.net = new PeerNetworkService() {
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
                    relayDialCount.incrementAndGet();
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
            if (homeRelayAddr != null) {
                this.sessionManager.start(0, seed, homeRelayAddr);
            } else {
                this.sessionManager.start(0, seed);
            }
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
            this.contactService = cs;

            OutboxWorker outbox = new OutboxWorker(storage, sessionManager, routing, listener, cs::refreshRoute, s -> { });
            cleanup.add(outbox);

            this.router = new JsonRpcRouter(idService, dir, sessionManager, net, storage, routing, cs);
            this.router.setInviteDiscoveryAddressSupplier(() -> homeRelayAddr);
            this.router.setOutboxWorker(outbox);
            this.router.setDiscoveryRepublishTrigger(this::publishRecordToHomeRelay);
            listener.setDelegate(router);

            if (homeRelayAddr != null) {
                awaitCondition(sessionManager::isRelayConnected);
                publishRecordToHomeRelay();
            }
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
