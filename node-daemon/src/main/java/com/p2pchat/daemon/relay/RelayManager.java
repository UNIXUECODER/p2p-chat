package com.p2pchat.daemon.relay;

import com.p2pchat.model.PeerId;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.network.RelaySession;
import com.p2pchat.storage.StorageService;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A-4b: owns the daemon's active relay lifecycle while keeping {@link RelaySession} single-relay.
 *
 * <ul>
 *   <li>Selects an initial active relay from {@code relays}, trying the persisted {@code relay.active}
 *       entry from {@code daemon_state} first (if still configured), then configured order, with a
 *       bounded connect timeout per candidate (default 5 s).
 *   <li>Persists the chosen active relay in {@code daemon_state} (never rewriting {@code config.json}).
 *   <li>Fails over to the next configured relay when the active relay has been continuously
 *       unreachable for {@code failoverAfter} (default 180 s), closing the old session, opening the
 *       new one, triggering discovery republishing, and reporting {@link RelayState#FAILED_OVER}.
 * </ul>
 */
public final class RelayManager implements AutoCloseable {

    public static final String STATE_KEY_ACTIVE_RELAY = "relay.active";
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_FAILOVER_AFTER = Duration.ofSeconds(180);

    private static final long NO_UNREACHABLE_TIMESTAMP = Long.MIN_VALUE;

    /** Observable relay status snapshot reported through {@code network.status} (A-4f). */
    public record Status(RelayState state, String activeRelay) {
    }

    private final PeerNetworkService network;
    private final List<String> configuredRelays;
    private final StorageService storage;
    private final RelayEventHandler downstreamHandler;
    private final Consumer<RelayFrame> storedAckHandler;
    private final Runnable onNetworkStatusChanged;
    private volatile Runnable onRelayChanged;
    private final Duration connectTimeout;
    private final Duration failoverAfter;
    private final Duration monitorInterval;
    private final Duration sessionInitialBackoff;
    private final Duration sessionMaxBackoff;
    private final Duration sessionKeepaliveInterval;
    private final Duration sessionPongTimeout;
    private final LongSupplier clock;
    private final Consumer<String> log;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "relay-manager");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile RelaySession activeSession;
    private volatile String activeRelay;
    private volatile RelayState state;
    private volatile CountDownLatch activeProbeLatch;
    private boolean failedOverThisRun;
    private long unreachableSinceMs = NO_UNREACHABLE_TIMESTAMP;
    private boolean failoverInProgress;

    public RelayManager(PeerNetworkService network,
                        List<String> relays,
                        StorageService storage,
                        RelayEventHandler downstreamHandler,
                        Consumer<RelayFrame> storedAckHandler,
                        Runnable onNetworkStatusChanged,
                        Runnable onRelayChanged,
                        Duration connectTimeout,
                        Duration failoverAfter,
                        Consumer<String> log) {
        this(network, relays, storage, downstreamHandler, storedAckHandler,
                onNetworkStatusChanged, onRelayChanged, connectTimeout, failoverAfter,
                defaultMonitorInterval(failoverAfter),
                Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(10),
                System::currentTimeMillis, log);
    }

    /** Full constructor enabling fast deterministic unit tests. */
    public RelayManager(PeerNetworkService network,
                        List<String> relays,
                        StorageService storage,
                        RelayEventHandler downstreamHandler,
                        Consumer<RelayFrame> storedAckHandler,
                        Runnable onNetworkStatusChanged,
                        Runnable onRelayChanged,
                        Duration connectTimeout,
                        Duration failoverAfter,
                        Duration monitorInterval,
                        Duration sessionInitialBackoff,
                        Duration sessionMaxBackoff,
                        Duration sessionKeepaliveInterval,
                        Duration sessionPongTimeout,
                        LongSupplier clock,
                        Consumer<String> log) {
        this.network = Objects.requireNonNull(network, "network must not be null");
        this.configuredRelays = List.copyOf(new LinkedHashSet<>(Objects.requireNonNull(relays, "relays must not be null")));
        this.storage = storage;
        this.downstreamHandler = downstreamHandler;
        this.storedAckHandler = storedAckHandler;
        this.onNetworkStatusChanged = onNetworkStatusChanged != null ? onNetworkStatusChanged : () -> { };
        this.onRelayChanged = onRelayChanged != null ? onRelayChanged : () -> { };
        this.connectTimeout = connectTimeout != null ? connectTimeout : DEFAULT_CONNECT_TIMEOUT;
        this.failoverAfter = failoverAfter != null ? failoverAfter : DEFAULT_FAILOVER_AFTER;
        this.monitorInterval = monitorInterval != null ? monitorInterval : defaultMonitorInterval(this.failoverAfter);
        this.sessionInitialBackoff = sessionInitialBackoff;
        this.sessionMaxBackoff = sessionMaxBackoff;
        this.sessionKeepaliveInterval = sessionKeepaliveInterval;
        this.sessionPongTimeout = sessionPongTimeout;
        this.clock = clock != null ? clock : System::currentTimeMillis;
        this.log = log != null ? log : ignored -> { };
        this.state = configuredRelays.isEmpty() ? RelayState.NONE_CONFIGURED : RelayState.CONNECTING;
        this.activeRelay = configuredRelays.isEmpty() ? null : initialCandidateOrder().get(0);
    }

    private static Duration defaultMonitorInterval(Duration failoverAfter) {
        long ms = failoverAfter != null ? failoverAfter.toMillis() : DEFAULT_FAILOVER_AFTER.toMillis();
        return Duration.ofMillis(Math.max(25L, Math.min(5_000L, Math.max(1L, ms / 4L))));
    }

    public void setOnRelayChanged(Runnable onRelayChanged) {
        this.onRelayChanged = onRelayChanged != null ? onRelayChanged : () -> { };
    }

    /** Starts candidate selection & failover monitoring asynchronously (returns immediately per A-4c). */
    public void startAsync() {
        if (!started.compareAndSet(false, true) || closed.get()) {
            return;
        }
        if (configuredRelays.isEmpty()) {
            state = RelayState.NONE_CONFIGURED;
            activeRelay = null;
            notifyStatusChanged();
            return;
        }
        try {
            scheduler.execute(this::runInitialSelection);
            scheduler.scheduleWithFixedDelay(this::checkFailoverOnManagerThread,
                    monitorInterval.toMillis(), monitorInterval.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // close() raced with startup
        }
    }

    public RelaySession activeSession() {
        return activeSession;
    }

    public String activeRelay() {
        return activeRelay;
    }

    public RelayState state() {
        if (configuredRelays.isEmpty()) {
            return RelayState.NONE_CONFIGURED;
        }
        RelaySession session = activeSession;
        if (session == null || !session.isConnected()) {
            return RelayState.CONNECTING;
        }
        return failedOverThisRun ? RelayState.FAILED_OVER : RelayState.CONNECTED;
    }

    public Status status() {
        return new Status(state(), activeRelay);
    }

    public boolean hasConfiguredRelays() {
        return !configuredRelays.isEmpty();
    }

    /** Triggers an immediate monitor check (useful in clock-injected tests). */
    void checkFailoverNowForTesting() {
        try {
            scheduler.submit(this::checkFailoverOnManagerThread).get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    private List<String> initialCandidateOrder() {
        if (configuredRelays.isEmpty()) {
            return List.of();
        }
        String persisted = storage != null ? storage.getDaemonState(STATE_KEY_ACTIVE_RELAY) : null;
        if (persisted == null || !configuredRelays.contains(persisted)) {
            return configuredRelays;
        }
        List<String> ordered = new ArrayList<>(configuredRelays.size());
        ordered.add(persisted);
        for (String relay : configuredRelays) {
            if (!relay.equals(persisted)) {
                ordered.add(relay);
            }
        }
        return List.copyOf(ordered);
    }

    private void runInitialSelection() {
        if (closed.get() || configuredRelays.isEmpty()) {
            return;
        }
        List<String> candidates = initialCandidateOrder();
        failoverInProgress = true;
        try {
            for (int i = 0; i < candidates.size(); i++) {
                if (closed.get()) {
                    return;
                }
                String candidate = candidates.get(i);
                RelaySession session = tryConnectCandidate(candidate);
                if (session != null) {
                    failedOverThisRun = (i > 0);
                    activeRelay = candidate;
                    activeSession = session;
                    unreachableSinceMs = NO_UNREACHABLE_TIMESTAMP;
                    state = failedOverThisRun ? RelayState.FAILED_OVER : RelayState.CONNECTED;
                    persistActiveRelay(candidate);
                    log.accept("relay " + (failedOverThisRun ? "failed over to " : "connected: ") + candidate);
                    notifyRelayChanged();
                    notifyStatusChanged();
                    return;
                }
            }
            if (closed.get()) {
                return;
            }
            // All candidates unreachable at boot: keep candidate 0 retrying asynchronously.
            String primary = candidates.get(0);
            installBackgroundSession(primary, false);
        } finally {
            failoverInProgress = false;
        }
    }

    private void installBackgroundSession(String relayMultiaddr, boolean markFailedOver) {
        CountDownLatch latch = new CountDownLatch(1);
        RelaySession session = newSession(relayMultiaddr, latch);
        activeProbeLatch = null;
        failedOverThisRun = markFailedOver;
        activeRelay = relayMultiaddr;
        activeSession = session;
        unreachableSinceMs = clock.getAsLong();
        state = RelayState.CONNECTING;
        session.connectAsync();
        notifyStatusChanged();
    }

    private RelaySession tryConnectCandidate(String candidate) {
        CountDownLatch connectedLatch = new CountDownLatch(1);
        activeProbeLatch = connectedLatch;
        RelaySession session = newSession(candidate, connectedLatch);
        activeRelay = candidate;
        activeSession = session;
        state = RelayState.CONNECTING;
        session.connectAsync();
        boolean connected = false;
        try {
            if (!session.isConnected()) {
                connectedLatch.await(connectTimeout.toMillis(), TimeUnit.MILLISECONDS);
            }
            connected = !closed.get() && session.isConnected();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            activeProbeLatch = null;
        }
        if (connected) {
            return session;
        }
        if (activeSession == session) {
            activeSession = null;
        }
        session.close();
        return null;
    }

    private RelaySession newSession(String relayMultiaddr, CountDownLatch probeLatch) {
        RelayEventHandler handler = new RelayEventHandler() {
            @Override
            public void onConnected(PeerId peerId, RelayController controller) {
                if (downstreamHandler != null) {
                    downstreamHandler.onConnected(peerId, controller);
                }
            }

            @Override
            public void onFrame(PeerId sender, RelayFrame frame) {
                if (downstreamHandler != null) {
                    downstreamHandler.onFrame(sender, frame);
                }
            }

            @Override
            public void onDisconnected(PeerId peerId, RelayController controller) {
                if (downstreamHandler != null) {
                    downstreamHandler.onDisconnected(peerId, controller);
                }
            }
        };
        final RelaySession[] holder = new RelaySession[1];
        RelaySession session = new RelaySession(
                network,
                relayMultiaddr,
                handler,
                () -> onSessionConnectivityChanged(holder[0], probeLatch),
                sessionInitialBackoff,
                sessionMaxBackoff,
                sessionKeepaliveInterval,
                sessionPongTimeout,
                connectTimeout);
        holder[0] = session;
        if (storedAckHandler != null) {
            session.setStoredAckHandler(storedAckHandler);
        }
        return session;
    }

    private void onSessionConnectivityChanged(RelaySession session, CountDownLatch probeLatch) {
        if (closed.get() || session == null) {
            return;
        }
        boolean connected = session.isConnected();
        if (connected && probeLatch != null) {
            probeLatch.countDown();
        }
        try {
            scheduler.execute(() -> handleConnectivityOnManagerThread(session, connected));
        } catch (RejectedExecutionException ignored) {
            // closing
        }
    }

    private void handleConnectivityOnManagerThread(RelaySession session, boolean connected) {
        if (closed.get() || failoverInProgress || session != activeSession) {
            return;
        }
        if (connected) {
            boolean wasAlreadyConnected = state != RelayState.CONNECTING && unreachableSinceMs == NO_UNREACHABLE_TIMESTAMP;
            unreachableSinceMs = NO_UNREACHABLE_TIMESTAMP;
            state = failedOverThisRun ? RelayState.FAILED_OVER : RelayState.CONNECTED;
            if (wasAlreadyConnected) {
                return;
            }
            persistActiveRelay(session.relayMultiaddr());
            log.accept("relay connected: " + session.relayMultiaddr());
            notifyRelayChanged();
        } else {
            if (unreachableSinceMs == NO_UNREACHABLE_TIMESTAMP) {
                unreachableSinceMs = clock.getAsLong();
            }
            if (state == RelayState.CONNECTING) {
                return;
            }
            state = RelayState.CONNECTING;
            log.accept("relay disconnected: " + session.relayMultiaddr());
        }
        notifyStatusChanged();
    }

    private void checkFailoverOnManagerThread() {
        if (closed.get() || failoverInProgress || configuredRelays.size() <= 1) {
            return;
        }
        RelaySession current = activeSession;
        if (current == null) {
            return;
        }
        if (current.isConnected()) {
            unreachableSinceMs = NO_UNREACHABLE_TIMESTAMP;
            return;
        }
        long now = clock.getAsLong();
        if (unreachableSinceMs == NO_UNREACHABLE_TIMESTAMP) {
            unreachableSinceMs = now;
            return;
        }
        if (now - unreachableSinceMs < failoverAfter.toMillis()) {
            return;
        }

        String previousRelay = activeRelay;
        List<String> backups = backupsAfter(previousRelay);
        if (backups.isEmpty()) {
            return;
        }

        failoverInProgress = true;
        try {
            log.accept("relay " + previousRelay + " unreachable for >= " + failoverAfter.toSeconds()
                    + " s; attempting failover");
            if (activeSession == current) {
                activeSession = null;
            }
            current.close();

            for (String candidate : backups) {
                if (closed.get()) {
                    return;
                }
                RelaySession replacement = tryConnectCandidate(candidate);
                if (replacement != null) {
                    failedOverThisRun = true;
                    activeRelay = candidate;
                    activeSession = replacement;
                    unreachableSinceMs = NO_UNREACHABLE_TIMESTAMP;
                    state = RelayState.FAILED_OVER;
                    persistActiveRelay(candidate);
                    log.accept("relay failed over from " + previousRelay + " to " + candidate);
                    notifyRelayChanged();
                    notifyStatusChanged();
                    return;
                }
            }
            if (!closed.get()) {
                // None of the backups succeeded right now; resume background reconnects on previousRelay
                // and reset the timer for another failoverAfter window.
                installBackgroundSession(previousRelay, failedOverThisRun);
            }
        } finally {
            failoverInProgress = false;
        }
    }

    private List<String> backupsAfter(String currentRelay) {
        int currentIndex = configuredRelays.indexOf(currentRelay);
        List<String> backups = new ArrayList<>(Math.max(0, configuredRelays.size() - 1));
        for (int offset = 1; offset < configuredRelays.size(); offset++) {
            int idx = (Math.max(0, currentIndex) + offset) % configuredRelays.size();
            String candidate = configuredRelays.get(idx);
            if (!candidate.equals(currentRelay)) {
                backups.add(candidate);
            }
        }
        return backups;
    }

    private void persistActiveRelay(String candidate) {
        if (storage == null || candidate == null) {
            return;
        }
        try {
            storage.setDaemonState(STATE_KEY_ACTIVE_RELAY, candidate);
        } catch (RuntimeException e) {
            log.accept("warning: failed to persist active relay choice: " + e.getMessage());
        }
    }

    private void notifyRelayChanged() {
        try {
            onRelayChanged.run();
        } catch (RuntimeException ignored) {
            // Best-effort hook
        }
    }

    private void notifyStatusChanged() {
        try {
            onNetworkStatusChanged.run();
        } catch (RuntimeException ignored) {
            // Best-effort hook
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        CountDownLatch probe = activeProbeLatch;
        if (probe != null) {
            probe.countDown();
        }
        scheduler.shutdownNow();
        RelaySession session = activeSession;
        activeSession = null;
        if (session != null) {
            session.close();
        }
    }
}
