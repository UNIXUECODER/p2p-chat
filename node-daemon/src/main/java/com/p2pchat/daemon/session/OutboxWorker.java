package com.p2pchat.daemon.session;

import com.p2pchat.crypto.PreKeyBundleCodec;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.OutboxEntry;
import com.p2pchat.storage.model.PeerRoute;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.libsignal.protocol.state.PreKeyBundle;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * F-8b: persistent outbound retry & reconciliation worker backed by {@code outbox}.
 *
 * <ul>
 *   <li>On startup, reschedules interrupted {@code SENDING} rows so crashes mid-send retry immediately.
 *   <li>Retries failed / interrupted outbound messages with exponential backoff
 *       ({@code 5 s -> 30 s -> 2 min -> 10 min} cap) up to {@code 7 days} max age, re-encrypting
 *       fresh Signal ciphertext on each attempt while preserving {@code messageId} and original
 *       {@code hlcTimestamp} (DR-3).
 *   <li>Never auto-retries {@code UNTRUSTED_IDENTITY} holds (explicit user verification / manual
 *       {@code messages.retry} required).
 *   <li>Honors relay {@code STORED} acknowledgements (DR-10): confirmed {@code SENT} messages stop
 *       resending; unconfirmed {@code SENT} messages are resent at most {@code 3} times spaced
 *       {@code >= 1 hour} apart.
 * </ul>
 */
public final class OutboxWorker implements AutoCloseable {

    /** Optional hook to refresh a peer's discovery route before retrying when no session/bundle exists. */
    @FunctionalInterface
    public interface BundleRefresher {
        CompletableFuture<PeerRoute> refreshRoute(PeerId peerId);
    }

    public static final long FIRST_RETRY_DELAY_MS = Duration.ofSeconds(5).toMillis();
    public static final long SECOND_RETRY_DELAY_MS = Duration.ofSeconds(30).toMillis();
    public static final long THIRD_RETRY_DELAY_MS = Duration.ofMinutes(2).toMillis();
    public static final long MAX_RETRY_BACKOFF_MS = Duration.ofMinutes(10).toMillis();

    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(2);
    public static final Duration DEFAULT_MAX_AGE = Duration.ofDays(7);
    /**
     * Waits before each resend of a sent but unconfirmed message; the last entry repeats. The
     * first comes after a recipient whose link dropped has had time to reconnect (60 s keepalive
     * plus 10 s pong timeout).
     */
    public static final List<Duration> DEFAULT_SENT_RESEND_DELAYS =
            List.of(Duration.ofMinutes(2), Duration.ofMinutes(15), Duration.ofHours(3));
    public static final int DEFAULT_MAX_UNCONFIRMED_SENT_RESENDS = 3;

    private static final int DUE_BATCH_LIMIT = 50;

    private final StorageService storage;
    private final SessionManager sessionManager;
    private final PeerRoutingTable routingTable;
    private final DaemonEventListener listener;
    private final BundleRefresher bundleRefresher;
    private final Duration pollInterval;
    private final Duration maxAge;
    private final List<Duration> sentResendDelays;
    /**
     * Ages at which a relay-held message with no receipt is sent again. "Held by the relay" is not
     * "received", and a receipt is sent only once, so it can be lost; a resend makes a recipient
     * that already has the message send it again.
     */
    private static final List<Duration> RELAY_HELD_RECHECKS = List.of(Duration.ofHours(1), Duration.ofHours(25));
    private final int maxUnconfirmedSentResends;
    private final LongSupplier clock;
    private final Consumer<String> log;
    private final Random bundleRandom = new SecureRandom();

    private final Object processLock = new Object();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    public OutboxWorker(StorageService storage,
                        SessionManager sessionManager,
                        PeerRoutingTable routingTable,
                        DaemonEventListener listener,
                        BundleRefresher bundleRefresher,
                        Consumer<String> log) {
        this(storage, sessionManager, routingTable, listener, bundleRefresher,
                DEFAULT_POLL_INTERVAL, DEFAULT_MAX_AGE, DEFAULT_SENT_RESEND_DELAYS,
                DEFAULT_MAX_UNCONFIRMED_SENT_RESENDS, System::currentTimeMillis, log);
    }

    public OutboxWorker(StorageService storage,
                        SessionManager sessionManager,
                        PeerRoutingTable routingTable,
                        DaemonEventListener listener,
                        BundleRefresher bundleRefresher,
                        Duration pollInterval,
                        Duration maxAge,
                        List<Duration> sentResendDelays,
                        int maxUnconfirmedSentResends,
                        LongSupplier clock,
                        Consumer<String> log) {
        this.storage = Objects.requireNonNull(storage, "storage must not be null");
        this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager must not be null");
        this.routingTable = Objects.requireNonNull(routingTable, "routingTable must not be null");
        this.listener = listener != null ? listener : DaemonEventListener.NONE;
        this.bundleRefresher = bundleRefresher;
        this.pollInterval = Objects.requireNonNull(pollInterval, "pollInterval must not be null");
        this.maxAge = Objects.requireNonNull(maxAge, "maxAge must not be null");
        this.sentResendDelays = List.copyOf(Objects.requireNonNull(sentResendDelays, "sentResendDelays must not be null"));
        if (this.sentResendDelays.isEmpty()) {
            throw new IllegalArgumentException("sentResendDelays must not be empty");
        }
        if (maxUnconfirmedSentResends < 0) {
            throw new IllegalArgumentException("maxUnconfirmedSentResends must be non-negative");
        }
        this.maxUnconfirmedSentResends = maxUnconfirmedSentResends;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.log = log != null ? log : ignored -> { };
    }

    /** Backoff schedule after {@code priorAttempts}: 5 s -> 30 s -> 2 min -> 10 min cap. */
    public static long nextBackoffDelayMillis(int priorAttempts) {
        if (priorAttempts <= 0) {
            return FIRST_RETRY_DELAY_MS;
        }
        if (priorAttempts == 1) {
            return SECOND_RETRY_DELAY_MS;
        }
        if (priorAttempts == 2) {
            return THIRD_RETRY_DELAY_MS;
        }
        return MAX_RETRY_BACKOFF_MS;
    }

    private long sentResendDelayMillis(int resendsSoFar) {
        return sentResendDelays.get(Math.min(resendsSoFar, sentResendDelays.size() - 1)).toMillis();
    }

    public synchronized void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        int recovered = storage.rescheduleStuckSendingOnStartup(clock.getAsLong());
        if (recovered > 0) {
            log.accept("[outbox] recovered " + recovered + " interrupted SENDING message(s) for retry");
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "outbox-worker");
            thread.setDaemon(true);
            return thread;
        });
        long periodMs = Math.max(50L, pollInterval.toMillis());
        scheduler.scheduleWithFixedDelay(this::safeProcessDue, 0L, periodMs, TimeUnit.MILLISECONDS);
    }

    /** Triggers an asynchronous outbox sweep if this worker is running. */
    public void triggerNow() {
        ScheduledExecutorService exec = this.scheduler;
        if (closed.get() || exec == null || exec.isShutdown()) {
            return;
        }
        try {
            exec.execute(this::safeProcessDue);
        } catch (RejectedExecutionException ignored) {
            // closing
        }
    }

    /** Accelerates retryable offline failures (not UNTRUSTED_IDENTITY and not SENT) and sweeps immediately. */
    public void onRelayConnected() {
        ScheduledExecutorService exec = this.scheduler;
        if (closed.get() || exec == null || exec.isShutdown()) {
            return;
        }
        try {
            exec.execute(() -> {
                if (closed.get()) {
                    return;
                }
                try {
                    storage.rescheduleRetryableFailures(clock.getAsLong());
                } catch (Exception e) {
                    log.accept("[outbox] failed to reschedule pending entries on relay connect: " + e.getMessage());
                }
                safeProcessDue();
            });
        } catch (RejectedExecutionException ignored) {
            // closing
        }
    }

    private void safeProcessDue() {
        if (closed.get()) {
            return;
        }
        try {
            processDueOnce();
        } catch (Exception e) {
            log.accept("[outbox] periodic outbox sweep failed: " + e.getMessage());
        }
    }

    /** Synchronously processes due entries once; returns how many active send attempts ran. */
    public int processDueOnce() {
        if (closed.get()) {
            return 0;
        }
        synchronized (processLock) {
            long now = clock.getAsLong();
            List<OutboxEntry> due = storage.listDueOutboxEntries(now, DUE_BATCH_LIMIT);
            int attempted = 0;
            for (OutboxEntry entry : due) {
                if (closed.get()) {
                    break;
                }
                if (processAutoEntryLocked(entry, now)) {
                    attempted++;
                }
            }
            return attempted;
        }
    }

    /** Manually retries a specific persisted message (invoked by {@code messages.retry}). */
    public CompletableFuture<ChatSendResult> retryMessageNow(
            String messageId, PeerId targetPeerId, PeerRoute resolvedRoute) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (processLock) {
                if (closed.get()) {
                    return new ChatSendResult(messageId, ConnectivityStatus.UNREACHABLE, SendFailureReason.UNREACHABLE.name());
                }
                Message message = storage.getMessage(messageId);
                if (message == null) {
                    throw new IllegalArgumentException("unknown messageId: " + messageId);
                }
                if (message.state() == DeliveryState.DELIVERED || message.state() == DeliveryState.READ) {
                    throw new IllegalStateException("message is already " + message.state());
                }
                long now = clock.getAsLong();
                OutboxEntry entry = storage.getOutboxEntry(messageId);
                if (entry == null) {
                    PeerId peer = targetPeerId != null
                            ? targetPeerId
                            : (resolvedRoute != null ? resolvedRoute.peerId() : null);
                    if (peer == null) {
                        throw new IllegalStateException("no target route/outbox entry for message " + messageId);
                    }
                    // A manual retry starts a new expiry window; the message's age must not expire it at once.
                    entry = new OutboxEntry(messageId, peer, 0, now, null, false, 0, now);
                    storage.saveOutboxEntry(entry);
                }
                PeerRoute route = resolvedRoute != null ? resolvedRoute : routingTable.get(entry.targetPeerId());
                SessionManager.ChatWireSendResult sendOutcome = performAttempt(entry, message, route);
                long finishNow = clock.getAsLong();
                return recordAttemptOutcome(entry, message, sendOutcome, finishNow);
            }
        });
    }

    private boolean processAutoEntryLocked(OutboxEntry entry, long now) {
        Message message = storage.getMessage(entry.messageId());
        if (message == null || message.state() == DeliveryState.DELIVERED || message.state() == DeliveryState.READ) {
            storage.deleteOutboxEntry(entry.messageId());
            return false;
        }
        long expiryAt = entry.createdAt() + maxAge.toMillis();
        if (now >= expiryAt) {
            if (message.state() == DeliveryState.SENDING || message.state() == DeliveryState.FAILED) {
                String expiredReason = entry.lastError() != null ? entry.lastError() : "EXPIRED";
                boolean changed = storage.updateDeliveryState(entry.messageId(), DeliveryState.FAILED);
                log.accept("[outbox] expired message " + entry.messageId() + " to " + entry.targetPeerId()
                        + " after " + maxAge.toDays() + " days (reason=" + expiredReason + ")");
                if (changed) {
                    listener.onDeliveryStateChanged(entry.messageId(), DeliveryState.FAILED, expiredReason);
                }
            } else if (message.state() == DeliveryState.SENT && storage.expireUnconfirmed(entry.messageId())) {
                log.accept("[outbox] no delivery receipt for message " + entry.messageId() + " to "
                        + entry.targetPeerId() + " after " + maxAge.toDays() + " days");
                listener.onDeliveryStateChanged(entry.messageId(), DeliveryState.FAILED, "EXPIRED");
            }
            storage.deleteOutboxEntry(entry.messageId());
            return false;
        }
        if (entry.nextAttemptAt() == Long.MAX_VALUE
                || SendFailureReason.UNTRUSTED_IDENTITY.name().equals(entry.lastError())) {
            return false;
        }

        if (message.state() == DeliveryState.SENT) {
            if (entry.relayStored()) {
                long recheckAt = entry.sentResends() < RELAY_HELD_RECHECKS.size()
                        ? entry.createdAt() + RELAY_HELD_RECHECKS.get(entry.sentResends()).toMillis()
                        : expiryAt;
                if (now < recheckAt) {
                    storage.updateOutboxAttempt(entry.messageId(), entry.attempts(),
                            Math.min(recheckAt, expiryAt), null, entry.sentResends());
                    return false;
                }
            }
            if (entry.sentResends() >= maxUnconfirmedSentResends) {
                storage.updateOutboxAttempt(entry.messageId(), entry.attempts(), expiryAt, entry.lastError(), entry.sentResends());
                return false;
            }
        }

        PeerRoute route = resolveRouteForRetry(entry.targetPeerId());
        SessionManager.ChatWireSendResult sendOutcome = performAttempt(entry, message, route);
        long finishNow = clock.getAsLong();
        recordAttemptOutcome(entry, message, sendOutcome, finishNow);
        return true;
    }

    private PeerRoute resolveRouteForRetry(PeerId targetPeerId) {
        PeerRoute route = routingTable.get(targetPeerId);
        if (!sessionManager.hasSession(targetPeerId)
                && (route == null || !route.hasPreKeyBundle())
                && bundleRefresher != null) {
            try {
                PeerRoute refreshed = bundleRefresher.refreshRoute(targetPeerId).get(5, TimeUnit.SECONDS);
                if (refreshed != null) {
                    return refreshed;
                }
            } catch (Exception e) {
                log.accept("[outbox] bundle refresh for " + targetPeerId + " did not succeed: " + e.getMessage());
            }
        }
        return route;
    }

    private SessionManager.ChatWireSendResult performAttempt(OutboxEntry entry, Message message, PeerRoute route) {
        String directMultiaddr = route != null ? route.directMultiaddr() : null;
        String relayMultiaddr = route != null ? route.relayMultiaddr() : null;
        PreKeyBundle bundle = decodeBundleIfPresent(route);
        try {
            return sessionManager.resendPersistedChatMessage(
                    message, entry.targetPeerId(), directMultiaddr, relayMultiaddr, bundle)
                    .get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.accept("[outbox] send attempt interrupted/failed for " + entry.messageId() + ": " + e);
            return new SessionManager.ChatWireSendResult(ConnectivityStatus.UNREACHABLE, SendFailureReason.UNREACHABLE);
        }
    }

    private ChatSendResult recordAttemptOutcome(OutboxEntry entry,
                                                Message message,
                                                SessionManager.ChatWireSendResult sendOutcome,
                                                long finishNow) {
        boolean isSentState = message.state() == DeliveryState.SENT;
        if (sendOutcome.status() != ConnectivityStatus.UNREACHABLE) {
            boolean stateChanged = storage.updateDeliveryState(entry.messageId(), DeliveryState.SENT);
            int nextSentResends = isSentState ? entry.sentResends() + 1 : entry.sentResends();
            long nextAttempt = finishNow + sentResendDelayMillis(nextSentResends);
            storage.updateOutboxAttempt(entry.messageId(), entry.attempts() + 1, nextAttempt, null, nextSentResends);
            if (stateChanged) {
                listener.onDeliveryStateChanged(entry.messageId(), DeliveryState.SENT);
            }
            return new ChatSendResult(entry.messageId(), sendOutcome.status());
        }

        SendFailureReason reason = sendOutcome.failureReason() != null
                ? sendOutcome.failureReason()
                : SendFailureReason.UNREACHABLE;
        if (isSentState) {
            // Keep SENT rank in messages, count against the max-3 unconfirmed SENT resend cap.
            int nextSentResends = entry.sentResends() + 1;
            long nextAt = nextSentResends >= maxUnconfirmedSentResends
                    ? entry.createdAt() + maxAge.toMillis()
                    : finishNow + sentResendDelayMillis(nextSentResends);
            storage.updateOutboxAttempt(entry.messageId(), entry.attempts() + 1, nextAt, reason.name(), nextSentResends);
            return new ChatSendResult(entry.messageId(), ConnectivityStatus.UNREACHABLE, reason.name());
        }

        boolean stateChanged = storage.updateDeliveryState(entry.messageId(), DeliveryState.FAILED);
        long nextAttemptAt = reason == SendFailureReason.UNTRUSTED_IDENTITY
                ? Long.MAX_VALUE
                : finishNow + nextBackoffDelayMillis(entry.attempts());
        storage.updateOutboxAttempt(
                entry.messageId(), entry.attempts() + 1, nextAttemptAt, reason.name(), entry.sentResends());
        if (stateChanged || !reason.name().equals(entry.lastError())) {
            listener.onDeliveryStateChanged(entry.messageId(), DeliveryState.FAILED, reason.name());
        }
        return new ChatSendResult(entry.messageId(), ConnectivityStatus.UNREACHABLE, reason.name());
    }

    private PreKeyBundle decodeBundleIfPresent(PeerRoute route) {
        if (route == null || !route.hasPreKeyBundle()) {
            return null;
        }
        try {
            return PreKeyBundleCodec.decode(route.preKeyBundle(), bundleRandom);
        } catch (InvalidKeyException e) {
            log.accept("[outbox] cached bundle for " + route.peerId() + " failed to decode: " + e.getMessage());
            return null;
        }
    }

    @Override
    public void close() {
        closed.set(true);
        ScheduledExecutorService exec = this.scheduler;
        if (exec != null) {
            exec.shutdownNow();
        }
    }
}
