package com.p2pchat.daemon.relay;

import com.p2pchat.daemon.contact.ContactAddResult;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.contact.InviteCode;
import com.p2pchat.daemon.contact.InviteCodeCodec;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.discovery.DiscoveryClientPool;
import com.p2pchat.daemon.discovery.DiscoveryPublisher;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.session.DaemonEventListener;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.identity.Identity;
import com.p2pchat.identity.IdentityService;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.DialableAddressResolver;
import com.p2pchat.network.DiscoveryLookupResult;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.Libp2pNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.network.RelayFrameType;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A-4g real-libp2p acceptance tests (criteria #2, #3, #4, #6, #7):
 * proves relay selection, failover + discovery republishing, persistence across restarts,
 * honoring invite {@code d} against two distinct discovery servers, and zero pre-key row growth
 * across forced republishes.
 */
class A4RelayAndDiscoveryAcceptanceTest {

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> toClose = new java.util.ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (int i = toClose.size() - 1; i >= 0; i--) {
            toClose.get(i).close();
        }
        toClose.clear();
    }

    private record TestRelay(Libp2pNetworkService network, String addr,
                             Map<String, byte[]> records, AtomicInteger lookups,
                             Map<String, RelayController> activeClients) {
    }

    private TestRelay startRelay(Path dir) throws Exception {
        Files.createDirectories(dir);
        IdentityService id = new JavaIdentityService(dir);
        id.createIdentity("relay");
        Map<String, byte[]> records = new ConcurrentHashMap<>();
        AtomicInteger lookups = new AtomicInteger();
        Map<String, RelayController> clients = new ConcurrentHashMap<>();
        Libp2pNetworkService net = new Libp2pNetworkService();
        net.start(0, id.rawPrivateKeySeed(), (s, d) -> { }, new RelayEventHandler() {
            @Override
            public void onConnected(PeerId peerId, RelayController controller) {
                clients.put(peerId.value(), controller);
            }

            @Override
            public void onFrame(PeerId sender, RelayFrame frame) {
                if (frame.type() == RelayFrameType.PING) {
                    RelayController c = clients.get(sender.value());
                    if (c != null) {
                        c.send(new RelayFrame(RelayFrameType.PONG, sender.value(), frame.payload()));
                    }
                }
            }

            @Override
            public void onDisconnected(PeerId peerId, RelayController controller) {
                clients.remove(peerId.value(), controller);
            }
        }, new DiscoveryRequestHandler() {
            @Override
            public void onPublish(PeerId publisher, byte[] payload) {
                records.put(publisher.value(), payload);
            }

            @Override
            public byte[] onLookup(String targetPeerId) {
                lookups.incrementAndGet();
                return records.get(targetPeerId);
            }
        });
        toClose.add(net::stop);
        String addr = DialableAddressResolver.resolve(net.listenAddresses());
        return new TestRelay(net, addr, records, lookups, clients);
    }

    @Test
    void failoverSwitchesRelayRepublishesDiscoveryAndPersistsAcrossRestart() throws Exception {
        TestRelay relay1 = startRelay(tempDir.resolve("relay1"));
        TestRelay relay2 = startRelay(tempDir.resolve("relay2"));

        Path daemonDir = Files.createDirectories(tempDir.resolve("daemonA"));
        IdentityService daemonId = new JavaIdentityService(daemonDir);
        Identity identity = daemonId.createIdentity("Alice");
        byte[] seed = daemonId.rawPrivateKeySeed();
        byte[] rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(identity.publicKey());

        SqliteDatabase db = SqliteDatabase.openOrCreate(daemonDir);
        toClose.add(db);
        SqliteStorageService storage = new SqliteStorageService(db);
        var signalStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(db, IdentityKeyPair.generate(), 1101));
        PreKeyManager preKeyManager = new PreKeyManager(signalStore);
        preKeyManager.ensurePoolReadyAndEncode();

        Libp2pNetworkService clientNet = new Libp2pNetworkService();
        toClose.add(clientNet::stop);
        DefaultFileTransferHandler ftHandler = new DefaultFileTransferHandler(storage, DaemonEventListener.NONE);
        SessionManager sessions = new SessionManager(clientNet, storage, signalStore, ftHandler);
        toClose.add(sessions::close);

        DiscoveryClientPool discoveryPool = new DiscoveryClientPool(
                clientNet::connectToDiscovery, Duration.ofSeconds(3), Duration.ofSeconds(3));
        toClose.add(discoveryPool);

        List<String> relays = List.of(relay1.addr(), relay2.addr());
        RelayManager relayManager = new RelayManager(
                clientNet, relays, storage, sessions.relayDownstreamHandler(), sessions::handleStoredAck,
                () -> { }, () -> { },
                Duration.ofSeconds(2), Duration.ofMillis(120), Duration.ofMillis(30),
                Duration.ofMillis(30), Duration.ofMillis(60), Duration.ofMillis(200), Duration.ofMillis(80),
                System::currentTimeMillis, msg -> { });
        toClose.add(relayManager);

        sessions.start(0, seed, relayManager::activeSession);
        String ownAddress = DialableAddressResolver.resolve(clientNet.listenAddresses());
        PeerId ownPeerId = sessions.localPeerId();

        DiscoveryPublisher publisher = new DiscoveryPublisher(new DiscoveryPublisher.PublishTarget() {
            @Override
            public String targetAddress() {
                return relayManager.activeRelay();
            }

            @Override
            public CompletableFuture<Void> publish(byte[] signedRecord) {
                return discoveryPool.publish(relayManager.activeRelay(), signedRecord);
            }
        }, () -> {
            byte[] pool = preKeyManager.ensurePoolReadyAndEncode();
            long seq = storage.nextDaemonSequence("discovery.sequence");
            long now = System.currentTimeMillis();
            DiscoveryRecord record = new DiscoveryRecord(
                    List.of(ownAddress), pool, relayManager.activeRelay(), now + 60_000L, seq, now);
            return DiscoveryRecordCodec.encodeSigned(record, rawPub, seed);
        }, Duration.ofHours(1), Duration.ofMillis(50), Duration.ofMillis(200), msg -> { }, () -> { });
        toClose.add(publisher);

        relayManager.setOnRelayChanged(publisher::requestPublish);
        relayManager.startAsync();

        waitUntil(() -> relayManager.state() == RelayState.CONNECTED && relay1.records().containsKey(ownPeerId.value()),
                Duration.ofSeconds(8));
        assertThat(storage.getDaemonState(RelayManager.STATE_KEY_ACTIVE_RELAY)).isEqualTo(relay1.addr());

        // Kill relay1 -> keepalive/stream drop + failoverAfter switches to relay2 & republishes discovery with relay2's addr!
        relay1.network().stop();
        waitUntil(() -> relayManager.state() == RelayState.FAILED_OVER
                        && relay2.addr().equals(relayManager.activeRelay())
                        && relay2.records().containsKey(ownPeerId.value()),
                Duration.ofSeconds(10));

        DiscoveryRecord decodedOnRelay2 = DiscoveryRecordCodec.verifyAndDecode(
                relay2.records().get(ownPeerId.value()), ownPeerId, System.currentTimeMillis());
        assertThat(decodedOnRelay2.relayMultiaddr()).isEqualTo(relay2.addr());
        assertThat(storage.getDaemonState(RelayManager.STATE_KEY_ACTIVE_RELAY)).isEqualTo(relay2.addr());

        // A-4g #7: 10 forced republishes keep pre-key tables constant.
        int ecPreKeysBefore = countRows(db, "signal_pre_keys");
        int signedBefore = countRows(db, "signal_signed_pre_keys");
        int kyberBefore = countRows(db, "signal_kyber_pre_keys");
        long initialPubTime = publisher.lastSuccessMillis();
        for (int i = 0; i < 10; i++) {
            publisher.requestPublish();
            Thread.sleep(25);
        }
        waitUntil(() -> publisher.lastSuccessMillis() > initialPubTime, Duration.ofSeconds(5));
        assertThat(countRows(db, "signal_pre_keys")).isEqualTo(ecPreKeysBefore);
        assertThat(countRows(db, "signal_signed_pre_keys")).isEqualTo(signedBefore);
        assertThat(countRows(db, "signal_kyber_pre_keys")).isEqualTo(kyberBefore);

        // Shut down daemon components, start relay1 back up on a fresh port/host (same list [relay1Fresh, relay2]),
        // and verify restart tries persisted relay2 FIRST!
        publisher.close();
        discoveryPool.close();
        relayManager.close();
        sessions.close();

        TestRelay relay1Fresh = startRelay(tempDir.resolve("relay1fresh"));
        Libp2pNetworkService restartedNet = new Libp2pNetworkService();
        toClose.add(restartedNet::stop);
        SessionManager restartedSessions = new SessionManager(
                restartedNet, storage, signalStore, new DefaultFileTransferHandler(storage, DaemonEventListener.NONE));
        toClose.add(restartedSessions::close);
        RelayManager restartedManager = new RelayManager(
                restartedNet,
                List.of(relay1Fresh.addr(), relay2.addr()),
                storage,
                restartedSessions.relayDownstreamHandler(),
                restartedSessions::handleStoredAck,
                () -> { },
                () -> { },
                Duration.ofSeconds(2),
                Duration.ofSeconds(60),
                Duration.ofMillis(50),
                Duration.ofMillis(30),
                Duration.ofMillis(60),
                Duration.ofSeconds(30),
                Duration.ofSeconds(5),
                System::currentTimeMillis,
                msg -> { });
        toClose.add(restartedManager);
        restartedSessions.start(0, seed, restartedManager::activeSession);
        restartedManager.startAsync();

        waitUntil(() -> restartedManager.state() == RelayState.CONNECTED, Duration.ofSeconds(5));
        assertThat(restartedManager.activeRelay()).isEqualTo(relay2.addr());
    }

    @Test
    void contactAddHonoursInviteDiscoveryAddressOverDefaultServer() throws Exception {
        TestRelay defaultServer = startRelay(tempDir.resolve("default-disc"));
        TestRelay foreignServer = startRelay(tempDir.resolve("foreign-disc"));

        // Publish Bob's signed discovery record ONLY to foreignServer.
        Path bobDir = Files.createDirectories(tempDir.resolve("bob"));
        IdentityService bobIdSvc = new JavaIdentityService(bobDir);
        Identity bobIdentity = bobIdSvc.createIdentity("Bob");
        byte[] bobSeed = bobIdSvc.rawPrivateKeySeed();
        byte[] bobRawPub = Ed25519RecordKeys.rawPublicKeyFromX509(bobIdentity.publicKey());
        PeerId bobPeerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(bobRawPub));

        SqliteDatabase bobDb = SqliteDatabase.openOrCreate(bobDir);
        toClose.add(bobDb);
        var bobStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(bobDb, IdentityKeyPair.generate(), 2201));
        byte[] bobBundle = new PreKeyManager(bobStore).ensurePoolReadyAndEncode();
        long now = System.currentTimeMillis();
        DiscoveryRecord bobRecord = new DiscoveryRecord(
                List.of("/ip4/203.0.113.50/tcp/9300/p2p/" + bobPeerId.value()),
                bobBundle,
                foreignServer.addr(),
                now + 60_000L,
                1L,
                now);
        byte[] bobSignedWire = DiscoveryRecordCodec.encodeSigned(bobRecord, bobRawPub, bobSeed);
        foreignServer.records().put(bobPeerId.value(), bobSignedWire);

        // Alice has defaultServer as her active relay, receives Bob's invite pointing to foreignServer (`d`).
        Path aliceDir = Files.createDirectories(tempDir.resolve("alice"));
        IdentityService aliceId = new JavaIdentityService(aliceDir);
        aliceId.createIdentity("Alice");
        Libp2pNetworkService aliceNet = new Libp2pNetworkService();
        toClose.add(aliceNet::stop);
        aliceNet.start(0, aliceId.rawPrivateKeySeed(), (s, d) -> { });

        SqliteDatabase aliceDb = SqliteDatabase.openOrCreate(aliceDir);
        toClose.add(aliceDb);
        SqliteStorageService aliceStorage = new SqliteStorageService(aliceDb);
        PeerRoutingTable routing = new PeerRoutingTable(aliceStorage);
        DiscoveryClientPool pool = new DiscoveryClientPool(
                aliceNet::connectToDiscovery, Duration.ofSeconds(3), Duration.ofSeconds(3));
        toClose.add(pool);
        ContactService contacts = new ContactService(
                pool::lookup, aliceStorage, routing, defaultServer.addr());

        String invite = InviteCodeCodec.encode(new InviteCode(bobPeerId, foreignServer.addr(), "Bob"));
        ContactAddResult added = contacts.addContact(invite).get(5, TimeUnit.SECONDS);

        assertThat(added).isInstanceOf(ContactAddResult.Added.class);
        assertThat(foreignServer.lookups().get()).isEqualTo(1);
        assertThat(defaultServer.lookups().get()).isZero();
        assertThat(routing.get(bobPeerId).relayMultiaddr()).isEqualTo(foreignServer.addr());
    }

    private static int countRows(SqliteDatabase db, String table) throws Exception {
        try (SqliteDatabase.Lease lease = db.lease();
             PreparedStatement st = lease.connection().prepareStatement("SELECT COUNT(*) FROM " + table);
             ResultSet rs = st.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static void waitUntil(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        assertThat(condition.getAsBoolean()).as("condition met within " + timeout).isTrue();
    }
}
