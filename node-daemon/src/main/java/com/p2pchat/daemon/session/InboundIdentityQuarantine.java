package com.p2pchat.daemon.session;

import com.p2pchat.daemon.crypto.ProvisionalIdentityStore;
import com.p2pchat.daemon.dispatch.DispatchedMessage;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.RelayController;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * F-5 / DR-4 inbound TOFU identity quarantine state machine, accessed exclusively on
 * {@link SessionManager}'s single-threaded {@code inboundExecutor}.
 *
 * <p>Holds decrypted application envelopes in memory (up to {@code maxMessagesPerPeer}) while a
 * newly observed sender's Signal identity key is still provisional (awaiting verification of their
 * Ed25519 F-5 identity-binding signature), releasing them in order once verified or purging both
 * the queued envelopes and the provisional Signal session/identity on expiry or forgery.
 */
final class InboundIdentityQuarantine {

    private static final Logger log = LoggerFactory.getLogger(InboundIdentityQuarantine.class);

    record QuarantinedEnvelope(
            DispatchedMessage message,
            long spoolId,
            RelayController ackController) {
    }

    private static final class PeerQuarantine {
        final long firstQueuedAtEpochMs;
        final Deque<QuarantinedEnvelope> messages = new ArrayDeque<>();

        PeerQuarantine(long firstQueuedAtEpochMs) {
            this.firstQueuedAtEpochMs = firstQueuedAtEpochMs;
        }
    }

    private final Map<String, PeerQuarantine> queues = new HashMap<>();
    private final ScheduledExecutorService scheduler;
    private final ExecutorService inboundExecutor;
    private volatile Duration ttl;
    private volatile int maxMessagesPerPeer;

    InboundIdentityQuarantine(
            ScheduledExecutorService scheduler,
            ExecutorService inboundExecutor,
            Duration defaultTtl,
            int defaultMaxMessagesPerPeer) {
        this.scheduler = scheduler;
        this.inboundExecutor = inboundExecutor;
        this.ttl = defaultTtl;
        this.maxMessagesPerPeer = defaultMaxMessagesPerPeer;
    }

    void setLimits(Duration ttl, int maxMessagesPerPeer) {
        this.ttl = ttl;
        this.maxMessagesPerPeer = maxMessagesPerPeer;
    }

    void remove(String peerIdValue) {
        queues.remove(peerIdValue);
    }

    List<QuarantinedEnvelope> release(String peerIdValue) {
        PeerQuarantine released = queues.remove(peerIdValue);
        return released == null ? List.of() : List.copyOf(released.messages);
    }

    void enqueue(
            PeerId sender,
            DispatchedMessage dispatched,
            long spoolId,
            RelayController ackController,
            Runnable sweepCallback,
            BiConsumer<Long, RelayController> spooledAckSink) {
        long now = System.currentTimeMillis();
        String key = sender.value();
        PeerQuarantine quarantine = queues.get(key);
        if (quarantine == null) {
            quarantine = new PeerQuarantine(now);
            queues.put(key, quarantine);
            long delayMs = Math.max(1L, ttl.toMillis() + 5L);
            scheduler.schedule(() -> inboundExecutor.submit(sweepCallback), delayMs, TimeUnit.MILLISECONDS);
        }
        if (quarantine.messages.size() >= maxMessagesPerPeer) {
            log.warn("quarantine capacity ({}) reached for provisional peer {}; dropping message",
                    maxMessagesPerPeer, sender);
            spooledAckSink.accept(spoolId, ackController);
            return;
        }
        quarantine.messages.addLast(new QuarantinedEnvelope(dispatched, spoolId, ackController));
    }

    void sweepExpired(
            ProvisionalIdentityStore provisionalStore,
            Function<String, Object> cryptoLockProvider,
            Consumer<String> capabilityEvictor,
            BiConsumer<Long, RelayController> spooledAckSink,
            Runnable onProvisionalIdentityPurged) {
        if (queues.isEmpty() || provisionalStore == null) {
            return;
        }
        long cutoffMs = System.currentTimeMillis() - ttl.toMillis();
        var it = queues.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getValue().firstQueuedAtEpochMs <= cutoffMs) {
                String peerIdValue = entry.getKey();
                PeerQuarantine expired = entry.getValue();
                it.remove();
                PeerId peerId = PeerId.of(peerIdValue);
                SignalProtocolAddress remote = new SignalProtocolAddress(peerIdValue, 1);
                capabilityEvictor.accept(peerIdValue);
                boolean removed;
                synchronized (cryptoLockProvider.apply(peerIdValue)) {
                    removed = provisionalStore.deleteIdentityAndSessionIfProvisional(remote);
                }
                for (QuarantinedEnvelope qe : expired.messages) {
                    spooledAckSink.accept(qe.spoolId(), qe.ackController());
                }
                if (removed) {
                    onProvisionalIdentityPurged.run();
                }
                log.warn("discarded expired F-5 quarantine and provisional identity for {}", peerId);
            }
        }
    }

    void rejectPeer(
            PeerId sender,
            SignalProtocolAddress remote,
            ProvisionalIdentityStore provisionalStore,
            String reason,
            Function<String, Object> cryptoLockProvider,
            Consumer<String> capabilityEvictor,
            BiConsumer<Long, RelayController> spooledAckSink,
            Runnable onProvisionalIdentityPurged) {
        PeerQuarantine removedQueue = queues.remove(sender.value());
        capabilityEvictor.accept(sender.value());
        boolean removed;
        synchronized (cryptoLockProvider.apply(sender.value())) {
            removed = provisionalStore.deleteIdentityAndSessionIfProvisional(remote);
        }
        if (removedQueue != null) {
            for (QuarantinedEnvelope qe : removedQueue.messages) {
                spooledAckSink.accept(qe.spoolId(), qe.ackController());
            }
        }
        if (removed) {
            onProvisionalIdentityPurged.run();
        }
        log.warn("REJECTED provisional peer {}: {}", sender, reason);
    }
}
