package com.p2pchat.daemon.relay;

import com.p2pchat.model.PeerId;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.OnEnvelopeMessage;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** A-4b / A-4f: persisted relay selection, candidate timeout, continuous-unreachability failover, and status reporting. */
class RelayManagerTest {

    private static final String RELAY_1 = "/ip4/203.0.113.1/tcp/9100/p2p/12D3KooWRelay111111111111111111111111111";
    private static final String RELAY_2 = "/ip4/203.0.113.2/tcp/9100/p2p/12D3KooWRelay222222222222222222222222222";
    private static final String RELAY_3 = "/ip4/203.0.113.3/tcp/9100/p2p/12D3KooWRelay333333333333333333333333333";

    @TempDir
    Path tempDir;

    private SqliteDatabase database;
    private SqliteStorageService storage;
    private ProgrammableRelayNetwork network;
    private RelayManager manager;

    @BeforeEach
    void setUp() {
        database = SqliteDatabase.openOrCreate(tempDir);
        storage = new SqliteStorageService(database);
        network = new ProgrammableRelayNetwork();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (manager != null) {
            manager.close();
        }
        database.close();
    }

    @Test
    void emptyRelaysConfigEntersNoneConfiguredWithoutDialing() {
        manager = newManager(List.of(), Duration.ofMillis(100), Duration.ofSeconds(10), new AtomicLong(1_000));
        manager.startAsync();

        assertThat(manager.hasConfiguredRelays()).isFalse();
        assertThat(manager.activeRelay()).isNull();
        assertThat(manager.activeSession()).isNull();
        assertThat(manager.state()).isEqualTo(RelayState.NONE_CONFIGURED);
        assertThat(network.dialLog).isEmpty();
    }

    @Test
    void unreachablePrimaryAtBootMovesToHealthyCandidateAndPersistsChoice() throws Exception {
        network.unreachable.add(RELAY_1);
        AtomicInteger relayChanges = new AtomicInteger();
        manager = new RelayManager(
                network,
                List.of(RELAY_1, RELAY_2),
                storage,
                null,
                null,
                () -> { },
                relayChanges::incrementAndGet,
                Duration.ofMillis(80),
                Duration.ofSeconds(10),
                Duration.ofMillis(30),
                Duration.ofMillis(10),
                Duration.ofMillis(30),
                Duration.ofMinutes(1),
                Duration.ofSeconds(1),
                System::currentTimeMillis,
                msg -> { });

        long t0 = System.nanoTime();
        manager.startAsync();
        long startupMs = (System.nanoTime() - t0) / 1_000_000L;
        assertThat(startupMs).isLessThan(500L);

        waitUntil(() -> manager.activeSession() != null && manager.activeSession().isConnected()
                && RELAY_2.equals(manager.activeRelay()), Duration.ofSeconds(3));

        assertThat(manager.state()).isEqualTo(RelayState.FAILED_OVER);
        assertThat(storage.getDaemonState(RelayManager.STATE_KEY_ACTIVE_RELAY)).isEqualTo(RELAY_2);
        assertThat(relayChanges.get()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void persistedActiveRelayIsTriedFirstOnRestart() throws Exception {
        storage.setDaemonState(RelayManager.STATE_KEY_ACTIVE_RELAY, RELAY_2);
        manager = newManager(List.of(RELAY_1, RELAY_2), Duration.ofMillis(100), Duration.ofSeconds(10), new AtomicLong(1_000));

        manager.startAsync();
        waitUntil(() -> manager.state() == RelayState.CONNECTED, Duration.ofSeconds(3));

        assertThat(manager.activeRelay()).isEqualTo(RELAY_2);
        assertThat(network.dialLog).isNotEmpty();
        assertThat(network.dialLog.get(0)).isEqualTo(RELAY_2);
    }

    @Test
    void failsOverAfterContinuousUnreachabilityAndIgnoresBriefDrops() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        AtomicInteger relayChanges = new AtomicInteger();
        CountDownLatch statusChanged = new CountDownLatch(1);
        manager = new RelayManager(
                network,
                List.of(RELAY_1, RELAY_2, RELAY_3),
                storage,
                null,
                null,
                statusChanged::countDown,
                relayChanges::incrementAndGet,
                Duration.ofMillis(100),
                Duration.ofSeconds(180),
                Duration.ofSeconds(60),
                Duration.ofMillis(20),
                Duration.ofMillis(40),
                Duration.ofMinutes(1),
                Duration.ofSeconds(1),
                clock::get,
                msg -> { });

        manager.startAsync();
        waitUntil(() -> manager.state() == RelayState.CONNECTED, Duration.ofSeconds(3));
        assertThat(manager.activeRelay()).isEqualTo(RELAY_1);

        // Drop RELAY_1 temporarily, then allow it to reconnect BEFORE failoverAfter expires -> must NOT switch.
        network.unreachable.add(RELAY_1);
        network.dropActiveController(RELAY_1);
        waitUntil(() -> manager.state() == RelayState.CONNECTING, Duration.ofSeconds(3));
        clock.addAndGet(90_000L); // half of 180 s
        manager.checkFailoverNowForTesting();
        assertThat(manager.activeRelay()).isEqualTo(RELAY_1);

        network.unreachable.remove(RELAY_1);
        waitUntil(() -> manager.state() == RelayState.CONNECTED, Duration.ofSeconds(3));
        int relayChangesBeforeFailover = relayChanges.get();

        // Now break RELAY_1 continuously beyond 180 s while RELAY_2 is healthy -> MUST switch to RELAY_2.
        network.unreachable.add(RELAY_1);
        network.dropActiveController(RELAY_1);
        waitUntil(() -> manager.state() == RelayState.CONNECTING, Duration.ofSeconds(3));

        clock.addAndGet(181_000L);
        manager.checkFailoverNowForTesting();

        waitUntil(() -> manager.state() == RelayState.FAILED_OVER
                && RELAY_2.equals(manager.activeRelay()), Duration.ofSeconds(3));
        assertThat(storage.getDaemonState(RelayManager.STATE_KEY_ACTIVE_RELAY)).isEqualTo(RELAY_2);
        assertThat(relayChanges.get()).isGreaterThan(relayChangesBeforeFailover);
        assertThat(network.closedControllersFor(RELAY_1)).isGreaterThanOrEqualTo(1);
    }

    private RelayManager newManager(List<String> relays, Duration connectTimeout, Duration failoverAfter, AtomicLong clock) {
        return new RelayManager(
                network,
                relays,
                storage,
                null,
                null,
                () -> { },
                () -> { },
                connectTimeout,
                failoverAfter,
                Duration.ofMillis(30),
                Duration.ofMillis(10),
                Duration.ofMillis(30),
                Duration.ofMinutes(1),
                Duration.ofSeconds(1),
                clock::get,
                msg -> { });
    }

    private static void waitUntil(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).as("condition met within " + timeout).isTrue();
    }

    private static final class ProgrammableRelayNetwork implements PeerNetworkService {
        final Set<String> unreachable = ConcurrentHashMap.newKeySet();
        final List<String> dialLog = new CopyOnWriteArrayList<>();
        final Map<String, FakeRelayController> activeControllers = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> closeCounts = new ConcurrentHashMap<>();

        void dropActiveController(String relayMultiaddr) {
            FakeRelayController controller = activeControllers.get(relayMultiaddr);
            if (controller != null) {
                controller.handler.onDisconnected(PeerId.of(relayMultiaddr.substring(relayMultiaddr.lastIndexOf("/p2p/") + 5)), controller);
            }
        }

        int closedControllersFor(String relayMultiaddr) {
            return closeCounts.getOrDefault(relayMultiaddr, new AtomicInteger()).get();
        }

        @Override
        public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) throws Exception {
            dialLog.add(relayMultiaddr);
            if (unreachable.contains(relayMultiaddr)) {
                throw new IOException("unreachable: " + relayMultiaddr);
            }
            FakeRelayController controller = new FakeRelayController(relayMultiaddr, onEvent,
                    () -> closeCounts.computeIfAbsent(relayMultiaddr, k -> new AtomicInteger()).incrementAndGet());
            activeControllers.put(relayMultiaddr, controller);
            return controller;
        }

        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) { }
        @Override public void stop() { }
        @Override public String[] listenAddresses() { return new String[0]; }
        @Override public long pingPeer(String multiaddr) { return 0; }
        @Override public void sendEnvelope(String multiaddr, byte[] data) { }
        @Override public void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) { }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler) { }
        @Override public DiscoveryController connectToDiscovery(String discoveryMultiaddr) { throw new UnsupportedOperationException(); }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) { }
    }

    private static final class FakeRelayController implements RelayController {
        final String relayMultiaddr;
        final RelayEventHandler handler;
        final Runnable onClose;
        final List<RelayFrame> sent = new ArrayList<>();

        FakeRelayController(String relayMultiaddr, RelayEventHandler handler, Runnable onClose) {
            this.relayMultiaddr = relayMultiaddr;
            this.handler = handler;
            this.onClose = onClose;
        }

        @Override
        public void send(RelayFrame frame) {
            sent.add(frame);
        }

        @Override
        public void close() {
            onClose.run();
        }
    }
}
