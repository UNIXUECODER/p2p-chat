package com.p2pchat.daemon.discovery;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A-4d: keeps this node's signed discovery record on the discovery server.
 *
 * <p>Nothing in the daemon published a record before this; only the {@code PublishSignedRecordMain}
 * demo did, with a 5-minute lifetime. The relay's registry is <b>in memory</b>, so a record also
 * vanishes whenever the relay restarts; {@link #requestPublish()} exists so the daemon can
 * republish the moment the relay session reconnects instead of waiting for the next refresh.
 *
 * <p>Behaviour: publish at {@link #start()}; on success schedule the next publish after {@code
 * refresh}; on failure retry with exponential backoff (initial..max) until it succeeds. {@link
 * #requestPublish()} cancels any pending wait and publishes now (a publish already running is not
 * interrupted). All work happens on one thread, so publishes never overlap.
 *
 * <p>The record contents come from {@link RecordSource}, called fresh each time so the expiry is
 * current. This class deliberately knows nothing about pre-keys: per the plan's A-4d trap, a source
 * must reuse existing pre-key material and never mint new keys per publish.
 */
public final class DiscoveryPublisher implements AutoCloseable {

    /** Builds the complete signed wire record for "now". */
    @FunctionalInterface
    public interface RecordSource {
        byte[] buildSignedRecord() throws Exception;
    }

    /** Dynamic publish target so active relay failovers redirect discovery writes seamlessly (A-4b). */
    public interface PublishTarget {
        String targetAddress();

        CompletableFuture<Void> publish(byte[] signedRecord);
    }

    private static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(20);

    private final PublishTarget target;
    private final RecordSource source;
    private final Duration refresh;
    private final Duration retryInitial;
    private final Duration retryMax;
    private final Consumer<String> log;
    private final Runnable onPublishSuccess;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "discovery-publisher");
        thread.setDaemon(true);
        return thread;
    });

    private ScheduledFuture<?> next;          // guarded by this
    private boolean closed;                    // guarded by this
    private int consecutiveFailures;           // scheduler thread only
    private volatile long lastSuccessMillis;   // 0 = never
    private volatile String lastError;
    /** Bumped by every {@link #requestPublish()}, so a request made mid-publish is not lost. */
    private final AtomicLong requestGeneration = new AtomicLong();

    public DiscoveryPublisher(DiscoveryClient client, RecordSource source, Duration refresh,
                              Duration retryInitial, Duration retryMax, Consumer<String> log) {
        this(clientTarget(Objects.requireNonNull(client, "client must not be null")),
                source, refresh, retryInitial, retryMax, log, () -> { });
    }

    public DiscoveryPublisher(PublishTarget target, RecordSource source, Duration refresh,
                              Duration retryInitial, Duration retryMax, Consumer<String> log,
                              Runnable onPublishSuccess) {
        this.target = Objects.requireNonNull(target, "target must not be null");
        this.source = Objects.requireNonNull(source, "source must not be null");
        this.refresh = Objects.requireNonNull(refresh, "refresh must not be null");
        this.retryInitial = Objects.requireNonNull(retryInitial, "retryInitial must not be null");
        this.retryMax = Objects.requireNonNull(retryMax, "retryMax must not be null");
        this.log = log != null ? log : ignored -> { };
        this.onPublishSuccess = onPublishSuccess != null ? onPublishSuccess : () -> { };
    }

    private static PublishTarget clientTarget(DiscoveryClient client) {
        return new PublishTarget() {
            @Override
            public String targetAddress() {
                return client.discoveryAddress();
            }

            @Override
            public CompletableFuture<Void> publish(byte[] signedRecord) {
                return client.publish(signedRecord);
            }
        };
    }

    /** Begins publishing; returns immediately. */
    public void start() {
        requestPublish();
    }

    /** Publish as soon as possible, replacing whatever wait is pending. Safe from any thread. */
    public synchronized void requestPublish() {
        requestGeneration.incrementAndGet();
        scheduleIn(Duration.ZERO);
    }

    /** Publishes immediately on the publisher thread and completes with the outcome of that attempt. */
    public CompletableFuture<Void> publishNow() {
        CompletableFuture<Void> promise = new CompletableFuture<>();
        synchronized (this) {
            if (closed) {
                return CompletableFuture.failedFuture(new IllegalStateException("DiscoveryPublisher is closed"));
            }
            requestGeneration.incrementAndGet();
            if (next != null) {
                next.cancel(false);
                next = null;
            }
            try {
                scheduler.execute(() -> {
                    Throwable failure = executePublishAttempt();
                    if (failure == null) {
                        promise.complete(null);
                    } else {
                        promise.completeExceptionally(failure);
                    }
                });
            } catch (RuntimeException e) {
                promise.completeExceptionally(e);
            }
        }
        return promise;
    }

    /** Epoch millis of the last successful publish, or 0 if none has succeeded yet. */
    public long lastSuccessMillis() {
        return lastSuccessMillis;
    }

    /** Message of the most recent failure, or {@code null} if the last attempt succeeded. */
    public String lastError() {
        return lastError;
    }

    private synchronized void scheduleIn(Duration delay) {
        if (closed) {
            return;
        }
        if (next != null) {
            next.cancel(false);
        }
        next = scheduler.schedule(this::publishOnce, delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void publishOnce() {
        executePublishAttempt();
    }

    private Throwable executePublishAttempt() {
        long generationAtStart = requestGeneration.get();
        try {
            byte[] record = source.buildSignedRecord();
            String destination = target.targetAddress();
            target.publish(record).get(PUBLISH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (consecutiveFailures > 0 || lastSuccessMillis == 0) {
                log.accept("published discovery record to " + destination);
            }
            consecutiveFailures = 0;
            lastError = null;
            lastSuccessMillis = System.currentTimeMillis();
            try {
                onPublishSuccess.run();
            } catch (RuntimeException ignored) {
                // Best-effort status hook
            }
            // A request that arrived while this publish was running must still be honoured.
            scheduleIn(requestGeneration.get() != generationAtStart ? Duration.ZERO : refresh);
            return null;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return e; // shutting down
            }
            Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            lastError = cause instanceof TimeoutException ? "publish timed out" : String.valueOf(cause.getMessage());
            long backoffMillis = Math.min(retryMax.toMillis(),
                    retryInitial.toMillis() << Math.min(consecutiveFailures, 20));
            consecutiveFailures++;
            log.accept("discovery publish failed (" + lastError + "); retrying in " + backoffMillis / 1000.0 + " s");
            scheduleIn(requestGeneration.get() != generationAtStart ? Duration.ZERO : Duration.ofMillis(backoffMillis));
            return cause;
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (next != null) {
            next.cancel(false);
        }
        scheduler.shutdownNow();
    }
}
