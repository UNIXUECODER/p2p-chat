package com.p2pchat.daemon.discovery;

import com.p2pchat.discovery.DiscoveryHandles;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.DiscoveryRecordException;
import com.p2pchat.discovery.SignedDiscoveryRecord;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A-4d: the daemon's single point of contact with one discovery server (the relay).
 *
 * <p>Two problems this exists to solve, both found by reading the code that preceded it:
 * <ul>
 *   <li>{@code PeerNetworkService.connectToDiscovery} dials anew on every call, waits with no
 *       timeout, and the controller it returns has no {@code close()}. Calling it per lookup would
 *       leak a stream each time and could hang a caller forever.
 *   <li>{@code DiscoveryProtocol} tracks one outstanding lookup per controller, so concurrent
 *       lookups on a shared controller are unsafe.
 * </ul>
 *
 * <p>So: every operation runs on one serial thread; every wait (dial and response) is bounded;
 * lookups reuse one cached controller and, if it turns out to be dead (relay restarted, idle
 * stream dropped), re-dial once and retry. Publishes always use a fresh dial, because they happen
 * rarely (hours apart) and {@code publish} is fire-and-forget, so a stale controller would fail
 * silently. At that rate the one un-closeable stream per publish is negligible; it disappears
 * when F-3b adds stream close.
 */
public final class DiscoveryClient implements AutoCloseable {

    /** The one network call this class needs; production passes {@code network::connectToDiscovery}. */
    @FunctionalInterface
    public interface Connector {
        DiscoveryController connect(String discoveryMultiaddr) throws Exception;
    }

    private final String discoveryAddress;
    private final Connector connector;
    private final Duration dialTimeout;
    private final Duration responseTimeout;

    /** Serializes every operation, and is the only thread that touches {@link #cached}. */
    private final ScheduledExecutorService serial = Executors.newSingleThreadScheduledExecutor(
            r -> daemonThread(r, "discovery-client"));
    /** Runs dials so a hung dial can be abandoned after {@link #dialTimeout}. */
    private final ExecutorService dialer = Executors.newCachedThreadPool(
            r -> daemonThread(r, "discovery-dial"));

    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(60);

    private final Duration idleTimeout;
    private DiscoveryController cached; // serial thread only
    private ScheduledFuture<?> idleEviction; // serial thread only
    private final AtomicBoolean closed = new AtomicBoolean();

    public DiscoveryClient(String discoveryAddress, Connector connector, Duration dialTimeout,
                           Duration responseTimeout) {
        this(discoveryAddress, connector, dialTimeout, responseTimeout, DEFAULT_IDLE_TIMEOUT);
    }

    /** Full constructor including {@code idleTimeout} after which a cached lookup controller is closed. */
    public DiscoveryClient(String discoveryAddress, Connector connector, Duration dialTimeout,
                           Duration responseTimeout, Duration idleTimeout) {
        this.discoveryAddress = discoveryAddress;
        this.connector = connector;
        this.dialTimeout = dialTimeout;
        this.responseTimeout = responseTimeout;
        this.idleTimeout = idleTimeout;
    }

    public String discoveryAddress() {
        return discoveryAddress;
    }

    /** Publishes {@code signedRecord}; completes exceptionally if the dial or write fails. */
    public CompletableFuture<Void> publish(byte[] signedRecord) {
        return CompletableFuture.runAsync(() -> {
            closeCached();
            DiscoveryController fresh = null;
            try {
                fresh = dial();
                fresh.publish(signedRecord);
            } catch (Exception e) {
                throw wrap(e);
            } finally {
                if (fresh != null) {
                    fresh.close();
                }
            }
        }, serial);
    }

    /**
     * Publishes {@code signedRecord} and immediately verifies it via a FIFO {@code LOOKUP} on the
     * same stream before closing, ensuring the frame crossed the WAN and was accepted by the
     * discovery server. Completes exceptionally with {@link DiscoveryPublishRejectedException} if
     * the server did not retain the expected record.
     */
    public CompletableFuture<Void> publishAndVerify(byte[] signedRecord) {
        final SignedDiscoveryRecord expected;
        final String expectedPeerId;
        final long expectedSeq;
        final String expectedHandle;
        final String verifyQuery;
        try {
            expected = DiscoveryRecordCodec.decodeUnverified(signedRecord);
            expectedPeerId = expected.derivedPeerId();
            expectedSeq = expected.record().sequence();
            expectedHandle = DiscoveryHandles.extractHandleOrNull(expected.extensions());
            verifyQuery = expectedHandle != null ? "@" + expectedHandle : expectedPeerId;
        } catch (DiscoveryRecordException e) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("invalid signed discovery record: " + e.getMessage(), e));
        }

        CompletableFuture<Void> result = new CompletableFuture<>();
        try {
            serial.execute(() -> {
                closeCached();
                DiscoveryController fresh = null;
                Throwable failure = null;
                try {
                    fresh = dial();
                    fresh.publish(signedRecord);
                    DiscoveryLookupResult verify = lookupOn(fresh, verifyQuery);
                    if (!verify.found() || verify.payload() == null || verify.payload().length == 0) {
                        throw new DiscoveryPublishRejectedException(
                                DiscoveryPublishRejectedException.Reason.NOT_STORED,
                                "discovery server did not store record for " + verifyQuery);
                    }
                    final SignedDiscoveryRecord stored;
                    final String storedHandle;
                    try {
                        stored = DiscoveryRecordCodec.decodeUnverified(verify.payload());
                        storedHandle = DiscoveryHandles.extractHandleOrNull(stored.extensions());
                    } catch (DiscoveryRecordException e) {
                        throw new DiscoveryPublishRejectedException(
                                DiscoveryPublishRejectedException.Reason.NOT_STORED,
                                "discovery server returned malformed record for " + verifyQuery + ": " + e.getMessage());
                    }
                    if (!expectedPeerId.equals(stored.derivedPeerId())) {
                        throw new DiscoveryPublishRejectedException(
                                DiscoveryPublishRejectedException.Reason.HANDLE_CONFLICT,
                                "handle @" + expectedHandle + " is already claimed on the discovery server");
                    }
                    if (stored.record().sequence() < expectedSeq) {
                        throw new DiscoveryPublishRejectedException(
                                DiscoveryPublishRejectedException.Reason.STALE_SEQUENCE,
                                "discovery server retained older sequence "
                                        + stored.record().sequence() + " < " + expectedSeq);
                    }
                    if (expectedHandle != null && !expectedHandle.equals(storedHandle)) {
                        throw new DiscoveryPublishRejectedException(
                                DiscoveryPublishRejectedException.Reason.NOT_STORED,
                                "discovery server stored record without handle @" + expectedHandle);
                    }
                } catch (Throwable e) {
                    failure = e;
                } finally {
                    if (fresh != null) {
                        try {
                            fresh.close();
                        } catch (RuntimeException ignored) {
                            // Best-effort stream close
                        }
                    }
                }
                if (failure == null) {
                    result.complete(null);
                } else {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException rejected) {
            result.completeExceptionally(rejected);
        }
        return result;
    }

    /** Looks up {@code targetPeerId}; retries once on a fresh dial if a cached controller fails. */
    public CompletableFuture<DiscoveryLookupResult> lookup(String targetPeerId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                boolean hadCached = cached != null;
                try {
                    return lookupOn(controller(), targetPeerId);
                } catch (Exception first) {
                    closeCached();
                    if (!hadCached) {
                        throw first;
                    }
                    return lookupOn(controller(), targetPeerId); // one retry on a fresh dial
                }
            } catch (Exception e) {
                closeCached();
                throw wrap(e);
            } finally {
                if (cached != null) {
                    scheduleIdleClose();
                }
            }
        }, serial);
    }

    private DiscoveryLookupResult lookupOn(DiscoveryController controller, String targetPeerId) throws Exception {
        CompletableFuture<DiscoveryLookupResult> pending = controller.lookup(targetPeerId);
        try {
            return pending.get(responseTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new IOException("discovery server did not answer within " + responseTimeout);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    private DiscoveryController controller() throws Exception {
        if (cached == null) {
            cached = dial();
        }
        return cached;
    }

    private DiscoveryController dial() throws Exception {
        Future<DiscoveryController> attempt = dialer.submit(() -> connector.connect(discoveryAddress));
        try {
            return attempt.get(dialTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            attempt.cancel(true);
            throw new IOException("could not reach discovery server " + discoveryAddress
                    + " within " + dialTimeout);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    private static RuntimeException wrap(Exception e) {
        return e instanceof RuntimeException runtime ? runtime
                : new IllegalStateException(e.getMessage() != null ? e.getMessage() : e.toString(), e);
    }

    private static Thread daemonThread(Runnable r, String name) {
        Thread thread = new Thread(r, name);
        thread.setDaemon(true);
        return thread;
    }

    private void scheduleIdleClose() {
        cancelIdleClose();
        if (closed.get() || idleTimeout == null || idleTimeout.isZero() || idleTimeout.isNegative()) {
            return;
        }
        idleEviction = serial.schedule(this::closeCached, idleTimeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void cancelIdleClose() {
        ScheduledFuture<?> task = idleEviction;
        idleEviction = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    private void closeCached() {
        cancelIdleClose();
        DiscoveryController controller = cached;
        cached = null;
        if (controller != null) {
            try {
                controller.close();
            } catch (RuntimeException ignored) {
                // Best-effort stream close
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Future<?> closing = serial.submit(this::closeCached);
        serial.shutdown();
        try {
            closing.get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            serial.shutdownNow();
        }
        dialer.shutdownNow();
    }
}
