package com.p2pchat.network;

import com.p2pchat.model.PeerId;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Bounded LRU pool of outbound {@link RelayController} connections to <i>foreign</i> relays
 * (relays distinct from this daemon's own home {@link RelaySession}).
 *
 * <p>Enables seamless cross-relay messaging when Alice (homed on Relay A) sends messages or file
 * chunks to Bob (homed on Relay B) while both are behind symmetric NATs:
 * <ul>
 *   <li>Connections are dialed lazily on demand, reused across consecutive sends (e.g. windowed
 *       file chunks), capped at {@code maxRelays} (evicting least-recently-used entries cleanly),
 *       and closed automatically after {@code idleTimeout} so foreign relays do not retain stale
 *       registrations.
 *   <li>Echoed {@link RelayFrameType#STORED} acknowledgements are forwarded to
 *       {@code storedAckHandler} so {@code OutboxWorker} tracks foreign-relay storage durability
 *       identically to home-relay sends.
 *   <li>Any {@link RelayFrameType#DELIVER} frames arriving on the stream while open are forwarded
 *       to {@code foreignDeliverHandler} so immediate replies or spooled frames are never dropped.
 * </ul>
 */
public final class ForeignRelayPool implements AutoCloseable {

    private static final System.Logger log = System.getLogger(ForeignRelayPool.class.getName());

    public static final int DEFAULT_MAX_RELAYS = 16;
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(60);

    private static final class PooledConnection {
        final String relayMultiaddr;
        final RelayController controller;
        volatile long lastUsedMillis;
        volatile boolean disconnected;

        PooledConnection(String relayMultiaddr, RelayController controller, long nowMillis) {
            this.relayMultiaddr = relayMultiaddr;
            this.controller = controller;
            this.lastUsedMillis = nowMillis;
        }
    }

    private final PeerNetworkService network;
    private final Consumer<RelayFrame> storedAckHandler;
    private final BiConsumer<RelayController, RelayFrame> foreignDeliverHandler;
    private final int maxRelays;
    private final long idleTimeoutMillis;
    private final LongSupplier clock;
    private final Map<String, PooledConnection> pool = new LinkedHashMap<>(16, 0.75f, true);
    /**
     * One monitor per foreign relay address: serializes first-dial + send so two concurrent forwards
     * to the same relay can never open two streams that replace (and evict) one another, which would
     * leave this peer unregistered on that relay and drop every reply routed back through it.
     */
    private final Map<String, Object> dialLocks = new ConcurrentHashMap<>();
    private final ExecutorService dialExecutor;
    private final ScheduledExecutorService evictionScheduler;
    private volatile boolean closed;

    public ForeignRelayPool(
            PeerNetworkService network,
            Consumer<RelayFrame> storedAckHandler,
            BiConsumer<RelayController, RelayFrame> foreignDeliverHandler) {
        this(network, storedAckHandler, foreignDeliverHandler,
                DEFAULT_MAX_RELAYS, DEFAULT_IDLE_TIMEOUT, System::currentTimeMillis);
    }

    public ForeignRelayPool(
            PeerNetworkService network,
            Consumer<RelayFrame> storedAckHandler,
            BiConsumer<RelayController, RelayFrame> foreignDeliverHandler,
            int maxRelays,
            Duration idleTimeout,
            LongSupplier clock) {
        this.network = Objects.requireNonNull(network, "network");
        this.storedAckHandler = storedAckHandler != null ? storedAckHandler : ignored -> { };
        this.foreignDeliverHandler = foreignDeliverHandler != null ? foreignDeliverHandler : (c, f) -> { };
        if (maxRelays < 1) {
            throw new IllegalArgumentException("maxRelays must be positive");
        }
        Objects.requireNonNull(idleTimeout, "idleTimeout");
        if (idleTimeout.isZero() || idleTimeout.isNegative()) {
            throw new IllegalArgumentException("idleTimeout must be positive");
        }
        this.maxRelays = maxRelays;
        this.idleTimeoutMillis = idleTimeout.toMillis();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.dialExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "foreign-relay-pool");
            t.setDaemon(true);
            return t;
        });
        this.evictionScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "foreign-relay-evictor");
            t.setDaemon(true);
            return t;
        });
        long sweepMs = Math.max(250L, this.idleTimeoutMillis / 2);
        this.evictionScheduler.scheduleWithFixedDelay(this::evictIdle, sweepMs, sweepMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Forwards {@code payload} to {@code targetPeerId} through {@code foreignRelayMultiaddr}.
     * Always resolves to {@code true} (sent) or {@code false} (dial/send failed), never throwing.
     */
    public CompletableFuture<Boolean> forward(
            String foreignRelayMultiaddr,
            String targetPeerId,
            byte[] payload,
            long trackingId) {
        if (closed || foreignRelayMultiaddr == null || foreignRelayMultiaddr.isBlank()
                || targetPeerId == null || targetPeerId.isBlank() || payload == null) {
            return CompletableFuture.completedFuture(false);
        }
        String normalizedAddr = foreignRelayMultiaddr.trim();
        return CompletableFuture.supplyAsync(() -> {
            if (closed) {
                return false;
            }
            RelayFrame frame = new RelayFrame(RelayFrameType.FORWARD, targetPeerId, payload, trackingId);
            synchronized (dialLocks.computeIfAbsent(normalizedAddr, ignored -> new Object())) {
                return forwardLocked(normalizedAddr, targetPeerId, frame);
            }
        }, dialExecutor);
    }

    private boolean forwardLocked(String normalizedAddr, String targetPeerId, RelayFrame frame) {
        {
            if (closed) {
                return false;
            }
            PooledConnection existing = getExistingActive(normalizedAddr);
            if (existing != null) {
                try {
                    existing.lastUsedMillis = clock.getAsLong();
                    existing.controller.send(frame);
                    return true;
                } catch (RuntimeException sendFailure) {
                    log.log(System.Logger.Level.DEBUG,
                            "cached foreign relay stream " + normalizedAddr + " failed on send; redialing once",
                            sendFailure);
                    removeAndClose(normalizedAddr, existing);
                }
            }

            PooledConnection fresh = dialAndCache(normalizedAddr);
            if (fresh == null) {
                return false;
            }
            try {
                fresh.lastUsedMillis = clock.getAsLong();
                fresh.controller.send(frame);
                return true;
            } catch (RuntimeException e) {
                log.log(System.Logger.Level.WARNING,
                        "foreign relay send to " + targetPeerId + " via " + normalizedAddr + " failed", e);
                removeAndClose(normalizedAddr, fresh);
                return false;
            }
        }
    }

    /** Sweeps and closes pooled connections idle for at least {@code idleTimeout}. */
    public int evictIdle() {
        long cutoff = clock.getAsLong() - idleTimeoutMillis;
        List<PooledConnection> expired = new ArrayList<>();
        synchronized (this) {
            Iterator<Map.Entry<String, PooledConnection>> it = pool.entrySet().iterator();
            while (it.hasNext()) {
                PooledConnection conn = it.next().getValue();
                if (conn.disconnected || conn.lastUsedMillis <= cutoff) {
                    it.remove();
                    expired.add(conn);
                }
            }
        }
        for (PooledConnection conn : expired) {
            safeClose(conn.controller);
        }
        return expired.size();
    }

    public synchronized int activeConnectionCount() {
        return pool.size();
    }

    private synchronized PooledConnection getExistingActive(String relayMultiaddr) {
        PooledConnection conn = pool.get(relayMultiaddr);
        if (conn != null && conn.disconnected) {
            pool.remove(relayMultiaddr);
            return null;
        }
        return conn;
    }

    private PooledConnection dialAndCache(String relayMultiaddr) {
        final PooledConnection[] holder = new PooledConnection[1];
        RelayController controller;
        try {
            controller = network.connectToRelay(relayMultiaddr, new RelayEventHandler() {
                @Override
                public void onConnected(PeerId peerId, RelayController c) {
                }

                @Override
                public void onFrame(PeerId peerId, RelayFrame frame) {
                    if (frame.type() == RelayFrameType.STORED) {
                        storedAckHandler.accept(frame);
                    } else if (frame.type() == RelayFrameType.DELIVER) {
                        PooledConnection current = holder[0];
                        RelayController c = current != null ? current.controller : null;
                        foreignDeliverHandler.accept(c, frame);
                    }
                }

                @Override
                public void onDisconnected(PeerId peerId, RelayController c) {
                    PooledConnection current = holder[0];
                    if (current != null) {
                        current.disconnected = true;
                        synchronized (ForeignRelayPool.this) {
                            pool.remove(relayMultiaddr, current);
                        }
                    }
                }
            });
        } catch (Exception e) {
            log.log(System.Logger.Level.WARNING, "failed to dial foreign relay " + relayMultiaddr, e);
            return null;
        }

        if (controller == null) {
            return null;
        }
        PooledConnection created = new PooledConnection(relayMultiaddr, controller, clock.getAsLong());
        holder[0] = created;

        List<PooledConnection> evicted = null;
        boolean closeImmediately = false;
        synchronized (this) {
            if (closed) {
                closeImmediately = true;
            } else {
                PooledConnection raced = pool.put(relayMultiaddr, created);
                if (raced != null && raced != created) {
                    evicted = new ArrayList<>(1);
                    evicted.add(raced);
                }
                while (pool.size() > maxRelays) {
                    Iterator<Map.Entry<String, PooledConnection>> it = pool.entrySet().iterator();
                    if (!it.hasNext()) {
                        break;
                    }
                    PooledConnection lru = it.next().getValue();
                    it.remove();
                    if (evicted == null) {
                        evicted = new ArrayList<>(1);
                    }
                    evicted.add(lru);
                }
            }
        }
        if (closeImmediately) {
            safeClose(controller);
            return null;
        }
        if (evicted != null) {
            for (PooledConnection old : evicted) {
                safeClose(old.controller);
            }
        }
        return created;
    }

    private void removeAndClose(String relayMultiaddr, PooledConnection conn) {
        synchronized (this) {
            pool.remove(relayMultiaddr, conn);
        }
        safeClose(conn.controller);
    }

    private static void safeClose(RelayController controller) {
        if (controller == null) {
            return;
        }
        try {
            controller.close();
        } catch (RuntimeException ignored) {
            // best-effort stream cleanup
        }
    }

    @Override
    public void close() {
        closed = true;
        evictionScheduler.shutdownNow();
        dialExecutor.shutdown();
        List<PooledConnection> remaining;
        synchronized (this) {
            remaining = new ArrayList<>(pool.values());
            pool.clear();
        }
        for (PooledConnection conn : remaining) {
            safeClose(conn.controller);
        }
    }
}
