package com.p2pchat.daemon.session;

import com.p2pchat.crypto.EncryptedFrameCodec;
import com.p2pchat.crypto.LibsignalSecureSessionService;
import com.p2pchat.daemon.crypto.PreKeyManager;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.messaging.HlcTimestamp;
import com.p2pchat.messaging.HybridLogicalClock;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.DeviceId;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.OnEnvelopeMessage;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.network.RelayFrameType;
import com.p2pchat.network.RelaySession;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.OutboxEntry;
import com.p2pchat.storage.model.PeerRoute;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.state.PreKeyBundle;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore;
import com.p2pchat.messaging.wire.ChatMessagePayload;
import com.p2pchat.messaging.wire.ChatMessageCodec;
import com.p2pchat.messaging.HlcTimestamp;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies F-8a (persist-before-send + typed failures) and F-8b (outbox recovery, backoff,
 * 7-day expiry, DR-3 fresh ciphertext, and DR-10 STORED correlation).
 */
class OutboxAndFailureTest {

    private static final String RELAY_ADDR =
            "/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWOutboxRelay11111111111111111111111";

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (int i = closeables.size() - 1; i >= 0; i--) {
            closeables.get(i).close();
        }
    }

    @Test
    void f8aTypedFailuresPersistBeforeSendEmitEventsAndPinUntrustedIdentity() throws Exception {
        NodeFixture alice = createNode("alice-f8a");
        NodeFixture bobFirst = createNode("bob-f8a-1");
        NodeFixture bobSecond = createNode("bob-f8a-2");

        String conv = ConversationIds.direct(alice.peerId, bobFirst.peerId);

        // 1. NO_SESSION_NO_BUNDLE: no session and null bundle -> persists FAILED + outbox, emits typed event.
        ChatSendResult noBundle = alice.sessions.sendChatMessage(
                bobFirst.peerId, bobFirst.directAddr, null, null, conv, "hello?").get(5, TimeUnit.SECONDS);

        assertThat(noBundle.status()).isEqualTo(ConnectivityStatus.UNREACHABLE);
        assertThat(noBundle.failureReason()).isEqualTo(SendFailureReason.NO_SESSION_NO_BUNDLE.name());
        assertThat(alice.storage.getMessage(noBundle.messageId()).state()).isEqualTo(DeliveryState.FAILED);
        OutboxEntry noBundleOutbox = alice.storage.getOutboxEntry(noBundle.messageId());
        assertThat(noBundleOutbox).isNotNull();
        assertThat(noBundleOutbox.lastError()).isEqualTo(SendFailureReason.NO_SESSION_NO_BUNDLE.name());
        assertThat(noBundleOutbox.nextAttemptAt()).isLessThan(Long.MAX_VALUE);
        awaitCondition(() -> alice.deliveryEvents.contains(noBundle.messageId() + ":FAILED:NO_SESSION_NO_BUNDLE"));

        // Pin Bob's initial identity key via real PreKeyBundle + send (creates session + identity row).
        PreKeyBundle bobBundle1 = bobFirst.firstBundle();
        ChatSendResult pinned = alice.sessions.sendChatMessage(
                bobFirst.peerId, bobFirst.directAddr, null, bobBundle1, conv, "pinned").get(5, TimeUnit.SECONDS);
        assertThat(pinned.status()).isEqualTo(ConnectivityStatus.DIRECT);
        assertThat(alice.storage.getMessage(pinned.messageId()).state()).isEqualTo(DeliveryState.SENT);

        // Simulate identity mismatch on another node presenting the same peerId but a different Signal identity key:
        // replace Alice's session (not identity) so establishSession(remote, bobSecondBundle) runs and throws UntrustedIdentityException.
        alice.signalStore.deleteSession(new SignalProtocolAddress(bobFirst.peerId.value(), 1));
        PreKeyBundle mismatchedBundle = bobSecond.firstBundle();

        ChatSendResult untrusted = alice.sessions.sendChatMessage(
                bobFirst.peerId, bobFirst.directAddr, null, mismatchedBundle, conv, "impostor?").get(5, TimeUnit.SECONDS);

        assertThat(untrusted.status()).isEqualTo(ConnectivityStatus.UNREACHABLE);
        assertThat(untrusted.failureReason()).isEqualTo(SendFailureReason.UNTRUSTED_IDENTITY.name());
        assertThat(alice.storage.getMessage(untrusted.messageId()).state()).isEqualTo(DeliveryState.FAILED);
        OutboxEntry untrustedOutbox = alice.storage.getOutboxEntry(untrusted.messageId());
        assertThat(untrustedOutbox).isNotNull();
        assertThat(untrustedOutbox.lastError()).isEqualTo(SendFailureReason.UNTRUSTED_IDENTITY.name());
        assertThat(untrustedOutbox.nextAttemptAt()).isEqualTo(Long.MAX_VALUE);
        awaitCondition(() -> alice.deliveryEvents.contains(untrusted.messageId() + ":FAILED:UNTRUSTED_IDENTITY"));

        // Remove prior outbox entries so only UNTRUSTED_IDENTITY stays in outbox,
        // and verify automatic outbox sweeps NEVER retry UNTRUSTED_IDENTITY even on relay reconnect reschedule.
        alice.storage.deleteOutboxEntry(noBundle.messageId());
        alice.storage.deleteOutboxEntry(pinned.messageId());
        alice.storage.rescheduleRetryableFailures(System.currentTimeMillis() + 1_000_000L);
        AtomicLong clock = new AtomicLong(System.currentTimeMillis() + 1_000_000L);
        OutboxWorker worker = new OutboxWorker(
                alice.storage, alice.sessions, alice.routingTable, alice.listener, null,
                Duration.ofSeconds(10), OutboxWorker.DEFAULT_MAX_AGE, OutboxWorker.DEFAULT_SENT_RESEND_DELAYS,
                3, clock::get, msg -> { });
        closeables.add(worker);
        assertThat(worker.processDueOnce()).isZero();
        assertThat(alice.storage.getOutboxEntry(untrusted.messageId()).attempts()).isEqualTo(1);
    }

    @Test
    void f8aStorageFailureLogsEmitsStorageReasonWithoutThrowing() throws Exception {
        NodeFixture alice = createNode("alice-storage-fail");
        PeerId bobId = PeerId.of("12D3KooWStorageTarget1111111111111111111111");
        StorageService failingStorage = (StorageService) Proxy.newProxyInstance(
                StorageService.class.getClassLoader(),
                new Class<?>[]{StorageService.class},
                (proxy, method, args) -> {
                    if ("runInTransaction".equals(method.getName())) {
                        throw new RuntimeException("simulated sqlite write failure");
                    }
                    return method.invoke(alice.storage, args);
                });
        List<String> events = new CopyOnWriteArrayList<>();
        DaemonEventListener eventListener = new DaemonEventListener() {
            @Override
            public void onDeliveryStateChanged(String messageId, DeliveryState newState, String failureReason) {
                events.add(messageId + ":" + newState + ":" + failureReason);
            }
        };
        SessionManager failingSm = new SessionManager(
                alice.network, failingStorage, alice.signalStore, new FileTransferHandler() { }, eventListener);
        failingSm.initializeForTesting(alice.peerId, alice.directAddr,
                new HybridLogicalClock(alice.peerId.value()),
                new LibsignalSecureSessionService(alice.signalStore, new SignalProtocolAddress(alice.peerId.value(), 1)),
                alice.seed);
        closeables.add(failingSm);

        ChatSendResult result = failingSm.sendChatMessage(
                bobId, "/ip4/127.0.0.1/tcp/9399/p2p/" + bobId.value(), null, null,
                ConversationIds.direct(alice.peerId, bobId), "should fail storage").get(5, TimeUnit.SECONDS);

        assertThat(result.status()).isEqualTo(ConnectivityStatus.UNREACHABLE);
        assertThat(result.failureReason()).isEqualTo(SendFailureReason.STORAGE.name());
        awaitCondition(() -> events.contains(result.messageId() + ":FAILED:STORAGE"));
    }

    @Test
    void f8bRecoversSendingCrashAndFollowsExponentialBackoffAndSevenDayExpiry() throws Exception {
        NodeFixture alice = createNode("alice-backoff");
        NodeFixture bob = createNode("bob-backoff");

        // Establish session cleanly first, then make network fail all direct sends.
        String conv = ConversationIds.direct(alice.peerId, bob.peerId);
        alice.routingTable.upsert(new PeerRoute(bob.peerId, bob.directAddr, null, "Bob", null, 10L));
        alice.sessions.sendChatMessage(
                bob.peerId, bob.directAddr, null, bob.firstBundle(), conv, "seed-session").get(5, TimeUnit.SECONDS);

        alice.network.failDirect.set(true);

        long t0 = 1_000_000_000L;
        String crashedMsgId = java.util.UUID.randomUUID().toString();
        alice.storage.saveConversation(new Conversation(conv, ConversationType.DIRECT, bob.peerId.value(), t0));
        alice.storage.saveMessage(new Message(
                crashedMsgId, conv, alice.peerId, DeviceId.DEFAULT,
                new HybridLogicalClock(alice.peerId.value()).now().toString(),
                "text/plain", "crashed-mid-send".getBytes(StandardCharsets.UTF_8), DeliveryState.SENDING, t0));
        // Future nextAttemptAt would delay recovery unless startup reschedules SENDING rows immediately.
        alice.storage.saveOutboxEntry(new OutboxEntry(crashedMsgId, bob.peerId, 0, t0 + 999_999L, null, false, 0, t0));

        AtomicLong clock = new AtomicLong(t0);
        OutboxWorker worker = new OutboxWorker(
                alice.storage, alice.sessions, alice.routingTable, alice.listener, null,
                Duration.ofHours(1), OutboxWorker.DEFAULT_MAX_AGE, OutboxWorker.DEFAULT_SENT_RESEND_DELAYS,
                3, clock::get, msg -> { });
        closeables.add(worker);
        worker.start();

        // Startup reschedules SENDING immediately -> first attempt runs and fails -> 5 s backoff.
        awaitCondition(() -> {
            Message m = alice.storage.getMessage(crashedMsgId);
            OutboxEntry o = alice.storage.getOutboxEntry(crashedMsgId);
            return m != null && m.state() == DeliveryState.FAILED && o != null && o.attempts() == 1;
        });
        assertThat(alice.storage.getOutboxEntry(crashedMsgId).nextAttemptAt()).isEqualTo(t0 + 5_000L);

        // Before 5 s -> not retried yet.
        clock.set(t0 + 4_999L);
        assertThat(worker.processDueOnce()).isZero();

        // At +5 s -> attempt 2 -> +30 s backoff.
        clock.set(t0 + 5_000L);
        assertThat(worker.processDueOnce()).isEqualTo(1);
        assertThat(alice.storage.getOutboxEntry(crashedMsgId).nextAttemptAt()).isEqualTo(clock.get() + 30_000L);

        // At +30 s -> attempt 3 -> +2 min backoff.
        clock.addAndGet(30_000L);
        assertThat(worker.processDueOnce()).isEqualTo(1);
        assertThat(alice.storage.getOutboxEntry(crashedMsgId).nextAttemptAt()).isEqualTo(clock.get() + 120_000L);

        // At +2 min -> attempt 4 -> +10 min cap.
        clock.addAndGet(120_000L);
        assertThat(worker.processDueOnce()).isEqualTo(1);
        assertThat(alice.storage.getOutboxEntry(crashedMsgId).nextAttemptAt()).isEqualTo(clock.get() + 600_000L);

        // At +10 min -> attempt 5 -> still +10 min cap.
        clock.addAndGet(600_000L);
        assertThat(worker.processDueOnce()).isEqualTo(1);
        assertThat(alice.storage.getOutboxEntry(crashedMsgId).nextAttemptAt()).isEqualTo(clock.get() + 600_000L);

        // Past 7 days -> expired outbox row deleted, message stays FAILED, zero sends performed.
        clock.set(t0 + Duration.ofDays(7).toMillis());
        assertThat(worker.processDueOnce()).isZero();
        assertThat(alice.storage.getOutboxEntry(crashedMsgId)).isNull();
        assertThat(alice.storage.getMessage(crashedMsgId).state()).isEqualTo(DeliveryState.FAILED);
    }

    @Test
    void f8bDr3ReEncryptsFreshCiphertextWithPreservedMessageIdAndHlcAndDedupesOnReceiver() throws Exception {
        NodeFixture alice = createNode("alice-dr3");
        NodeFixture bob = createNode("bob-dr3");

        String conv = ConversationIds.direct(alice.peerId, bob.peerId);
        alice.routingTable.upsert(new PeerRoute(bob.peerId, bob.directAddr, null, "Bob", null, 10L));

        // Establish session cleanly on attempt 0.
        alice.sessions.sendChatMessage(
                bob.peerId, bob.directAddr, null, bob.firstBundle(), conv, "warmup").get(5, TimeUnit.SECONDS);
        byte[] warmupWire = alice.network.directWires.get(alice.network.directWires.size() - 1);
        bob.sessions.submitInboundEnvelopeForTesting(alice.peerId, warmupWire).get(5, TimeUnit.SECONDS);

        // Next send fails transport once, capturing its initial encrypted wire frame.
        alice.network.failDirect.set(true);
        ChatSendResult failed = alice.sessions.sendChatMessage(
                bob.peerId, bob.directAddr, null, null, conv, "retry-me").get(5, TimeUnit.SECONDS);
        assertThat(failed.status()).isEqualTo(ConnectivityStatus.UNREACHABLE);
        Message persistedBeforeRetry = alice.storage.getMessage(failed.messageId());
        assertThat(persistedBeforeRetry.state()).isEqualTo(DeliveryState.FAILED);
        assertThat(alice.network.attemptedFailedDirectWires).hasSize(1);
        byte[] firstCipherWire = alice.network.attemptedFailedDirectWires.get(0);

        // Transport recovers; OutboxWorker retries and produces fresh Signal ciphertext.
        alice.network.failDirect.set(false);
        alice.sessions.resetDirectBackoffForTesting(bob.peerId);
        AtomicLong clock = new AtomicLong(System.currentTimeMillis() + 10_000L);
        OutboxWorker worker = new OutboxWorker(
                alice.storage, alice.sessions, alice.routingTable, alice.listener, null,
                Duration.ofHours(1), OutboxWorker.DEFAULT_MAX_AGE, OutboxWorker.DEFAULT_SENT_RESEND_DELAYS,
                3, clock::get, msg -> { });
        closeables.add(worker);

        assertThat(worker.processDueOnce()).isEqualTo(1);
        assertThat(alice.storage.getMessage(failed.messageId()).state()).isEqualTo(DeliveryState.SENT);
        byte[] retryCipherWire = alice.network.directWires.get(alice.network.directWires.size() - 1);
        assertThat(Arrays.equals(
                EncryptedFrameCodec.decode(firstCipherWire).ciphertext(),
                EncryptedFrameCodec.decode(retryCipherWire).ciphertext())).isFalse();

        // Bob decrypts BOTH the retried wire AND the belatedly arriving initial wire:
        // both must decrypt cleanly, persist ONCE with original HLC/messageId, and fire 1 UI event.
        bob.sessions.submitInboundEnvelopeForTesting(alice.peerId, retryCipherWire).get(5, TimeUnit.SECONDS);
        bob.sessions.submitInboundEnvelopeForTesting(alice.peerId, firstCipherWire).get(5, TimeUnit.SECONDS);

        awaitCondition(() -> bob.storage.getMessage(failed.messageId()) != null);
        Message receivedOnBob = bob.storage.getMessage(failed.messageId());
        assertThat(receivedOnBob.hlcTimestamp()).isEqualTo(persistedBeforeRetry.hlcTimestamp());
        assertThat(bob.receivedMessageIds.stream().filter(id -> id.equals(failed.messageId())).count()).isEqualTo(1L);
    }

    @Test
    void f8bDr10RelayStoredStopsResendsWhileUnconfirmedSentCapsAtThreeResendsAndReceiptDeletesOutbox() throws Exception {
        NodeFixture alice = createNode("alice-dr10");
        NodeFixture bob = createNode("bob-dr10");

        alice.network.relayEchoStored.set(true);
        RelaySession relaySession = new RelaySession(alice.network, RELAY_ADDR);
        relaySession.connect();
        alice.sessions.setRelaySessionForTesting(relaySession);
        closeables.add(relaySession);

        String conv = ConversationIds.direct(alice.peerId, bob.peerId);
        alice.routingTable.upsert(new PeerRoute(bob.peerId, null, RELAY_ADDR, "Bob", null, 10L));

        // 1. Send via relay with STORED echo enabled -> relayStored=true -> rechecked at 1 h and 25 h only.
        ChatSendResult storedSend = alice.sessions.sendChatMessage(
                bob.peerId, null, RELAY_ADDR, bob.firstBundle(), conv, "stored-by-relay").get(5, TimeUnit.SECONDS);
        assertThat(storedSend.status()).isEqualTo(ConnectivityStatus.RELAYED);
        alice.sessions.awaitPendingInboundAndAckTasksForTesting();

        OutboxEntry storedOutbox = alice.storage.getOutboxEntry(storedSend.messageId());
        assertThat(storedOutbox).isNotNull();
        assertThat(storedOutbox.relayStored()).isTrue();
        int initialRelayCount = alice.network.relayedFrames.size();

        AtomicLong clock = new AtomicLong(storedOutbox.createdAt());
        OutboxWorker worker = new OutboxWorker(
                alice.storage, alice.sessions, alice.routingTable, alice.listener, null,
                Duration.ofHours(1), OutboxWorker.DEFAULT_MAX_AGE, OutboxWorker.DEFAULT_SENT_RESEND_DELAYS,
                3, clock::get, msg -> { });
        closeables.add(worker);

        long sentAt = storedOutbox.createdAt();
        clock.set(sentAt + Duration.ofMinutes(30).toMillis());
        assertThat(worker.processDueOnce()).isZero();
        clock.set(sentAt + Duration.ofHours(1).toMillis());
        assertThat(worker.processDueOnce()).isEqualTo(1);
        alice.sessions.awaitPendingInboundAndAckTasksForTesting();
        clock.set(sentAt + Duration.ofHours(3).toMillis());
        assertThat(worker.processDueOnce()).isZero();
        clock.set(sentAt + Duration.ofHours(25).toMillis());
        assertThat(worker.processDueOnce()).isEqualTo(1);
        alice.sessions.awaitPendingInboundAndAckTasksForTesting();
        clock.set(sentAt + Duration.ofDays(3).toMillis());
        assertThat(worker.processDueOnce()).isZero();
        assertThat(alice.network.relayedFrames).hasSize(initialRelayCount + 2);

        // Receipt settling DELIVERED removes the outbox row immediately.
        alice.storage.updateDeliveryState(storedSend.messageId(), DeliveryState.DELIVERED);
        assertThat(alice.storage.getOutboxEntry(storedSend.messageId())).isNull();

        // 2. Unconfirmed SENT (no STORED echo): max 3 resends spaced >= 1 hour, then stops.
        alice.network.relayEchoStored.set(false);
        ChatSendResult unconfirmedSend = alice.sessions.sendChatMessage(
                bob.peerId, null, RELAY_ADDR, null, conv, "no-stored-ack").get(5, TimeUnit.SECONDS);
        assertThat(unconfirmedSend.status()).isEqualTo(ConnectivityStatus.RELAYED);
        int countAfterInitial = alice.network.relayedFrames.size();
        clock.set(alice.storage.getOutboxEntry(unconfirmedSend.messageId()).createdAt());

        for (int i = 0; i < 5; i++) {
            clock.addAndGet(Duration.ofHours(3).toMillis());
            worker.processDueOnce();
        }
        assertThat(alice.network.relayedFrames).hasSize(countAfterInitial + 3);
        assertThat(alice.storage.getOutboxEntry(unconfirmedSend.messageId()).sentResends()).isEqualTo(3);
    }

    @Test
    void liveForwardAckKeepsResendingAndUnconfirmedMessageExpiresAsFailed() throws Exception {
        NodeFixture alice = createNode("alice-live");
        NodeFixture bob = createNode("bob-live");

        // The relay forwards live (spoolId 0) into a link that never delivers.
        alice.network.relayEchoStored.set(true);
        alice.network.echoSpoolId.set(RelayFrame.LIVE_DELIVERY_SPOOL_ID);
        RelaySession relaySession = new RelaySession(alice.network, RELAY_ADDR);
        relaySession.connect();
        alice.sessions.setRelaySessionForTesting(relaySession);
        closeables.add(relaySession);

        String conv = ConversationIds.direct(alice.peerId, bob.peerId);
        alice.routingTable.upsert(new PeerRoute(bob.peerId, null, RELAY_ADDR, "Bob", null, 10L));

        ChatSendResult sent = alice.sessions.sendChatMessage(
                bob.peerId, null, RELAY_ADDR, bob.firstBundle(), conv, "into-the-void").get(5, TimeUnit.SECONDS);
        alice.sessions.awaitPendingInboundAndAckTasksForTesting();

        OutboxEntry entry = alice.storage.getOutboxEntry(sent.messageId());
        assertThat(entry.relayStored()).isFalse();
        int framesAfterSend = alice.network.relayedFrames.size();

        AtomicLong clock = new AtomicLong(entry.createdAt());
        OutboxWorker worker = new OutboxWorker(
                alice.storage, alice.sessions, alice.routingTable, alice.listener, null,
                Duration.ofHours(1), OutboxWorker.DEFAULT_MAX_AGE, OutboxWorker.DEFAULT_SENT_RESEND_DELAYS,
                3, clock::get, msg -> { });
        closeables.add(worker);

        // Resends come 2 min, then 15 min, then 3 h apart, and then stop.
        clock.set(entry.nextAttemptAt());
        assertThat(worker.processDueOnce()).isEqualTo(1);
        assertThat(alice.storage.getOutboxEntry(sent.messageId()).nextAttemptAt())
                .isEqualTo(clock.get() + Duration.ofMinutes(15).toMillis());
        clock.addAndGet(Duration.ofMinutes(15).toMillis());
        assertThat(worker.processDueOnce()).isEqualTo(1);
        assertThat(alice.storage.getOutboxEntry(sent.messageId()).nextAttemptAt())
                .isEqualTo(clock.get() + Duration.ofHours(3).toMillis());
        clock.addAndGet(Duration.ofHours(3).toMillis());
        assertThat(worker.processDueOnce()).isEqualTo(1);
        clock.addAndGet(Duration.ofHours(3).toMillis());
        assertThat(worker.processDueOnce()).isZero();
        assertThat(alice.network.relayedFrames).hasSize(framesAfterSend + 3);

        clock.set(entry.createdAt() + Duration.ofDays(7).toMillis());
        worker.processDueOnce();
        assertThat(alice.storage.getOutboxEntry(sent.messageId())).isNull();
        assertThat(alice.storage.getMessage(sent.messageId()).state()).isEqualTo(DeliveryState.FAILED);
        assertThat(alice.deliveryEvents).contains(sent.messageId() + ":FAILED:EXPIRED");
    }

    @Test
    void nothingIsSentToABlockedPeer() throws Exception {
        NodeFixture alice = createNode("alice-block");
        NodeFixture bob = createNode("bob-block");
        RelaySession relaySession = new RelaySession(alice.network, RELAY_ADDR);
        relaySession.connect();
        alice.sessions.setRelaySessionForTesting(relaySession);
        closeables.add(relaySession);
        String conv = ConversationIds.direct(alice.peerId, bob.peerId);
        alice.routingTable.upsert(new PeerRoute(bob.peerId, null, RELAY_ADDR, "Bob", null, 10L));
        alice.sessions.sendChatMessage(
                bob.peerId, null, RELAY_ADDR, bob.firstBundle(), conv, "before blocking").get(5, TimeUnit.SECONDS);
        int before = alice.network.relayedFrames.size();

        alice.storage.blockPeer(bob.peerId, null, 1L);
        alice.sessions.markConversationRead(
                bob.peerId, null, RELAY_ADDR, conv, new HlcTimestamp(9000L, 1, bob.peerId.value()).toString())
                .get(5, TimeUnit.SECONDS);
        assertThat(alice.network.relayedFrames).hasSize(before);

        alice.storage.unblockPeer(bob.peerId); // control: the same call does send once unblocked
        alice.sessions.markConversationRead(
                bob.peerId, null, RELAY_ADDR, conv, new HlcTimestamp(9001L, 1, bob.peerId.value()).toString())
                .get(5, TimeUnit.SECONDS);
        assertThat(alice.network.relayedFrames).hasSize(before + 1);
    }

    @Test
    void anUnreadableMessageRepairsTheSessionAndIsResent() throws Exception {
        NodeFixture alice = createNode("alice-repair");
        NodeFixture bob = createNode("bob-repair");
        for (NodeFixture node : List.of(alice, bob)) {
            RelaySession relay = new RelaySession(node.network, RELAY_ADDR);
            relay.connect();
            node.sessions.setRelaySessionForTesting(relay);
            closeables.add(relay);
            node.network.failDirect.set(true); // everything goes by relay, where deliver() can see it
        }
        alice.routingTable.upsert(new PeerRoute(bob.peerId, null, RELAY_ADDR, "Bob", null, 10L));
        bob.routingTable.upsert(new PeerRoute(alice.peerId, null, RELAY_ADDR, "Alice", null, 10L));
        PreKeyBundle alicesBundle = alice.firstBundle();
        bob.sessions.setRepairTargetLookup(peer -> CompletableFuture.completedFuture(
                new SessionManager.RepairTarget(alicesBundle, null, RELAY_ADDR)));
        String conv = ConversationIds.direct(alice.peerId, bob.peerId);
        AtomicInteger toBob = new AtomicInteger();
        AtomicInteger toAlice = new AtomicInteger();

        alice.sessions.sendChatMessage(bob.peerId, null, RELAY_ADDR, bob.firstBundle(), conv, "one")
                .get(5, TimeUnit.SECONDS);
        deliver(alice, bob, toBob);
        deliver(bob, alice, toAlice); // handshake response and receipt: Alice's session is now acknowledged

        bob.signalStore.deleteAllSessions(alice.peerId.value()); // Bob loses the session
        ChatSendResult lost = alice.sessions
                .sendChatMessage(bob.peerId, null, RELAY_ADDR, null, conv, "two").get(5, TimeUnit.SECONDS);
        int bobFrames = bob.network.relayedFrames.size();
        deliver(alice, bob, toBob);
        assertThat(bob.receivedMessageIds).doesNotContain(lost.messageId());

        awaitCondition(() -> bob.network.relayedFrames.size() > bobFrames); // the resend request
        deliver(bob, alice, toAlice);
        OutboxWorker worker = new OutboxWorker(
                alice.storage, alice.sessions, alice.routingTable, alice.listener, null,
                Duration.ofHours(1), OutboxWorker.DEFAULT_MAX_AGE, OutboxWorker.DEFAULT_SENT_RESEND_DELAYS,
                3, () -> System.currentTimeMillis() + 1, msg -> { });
        closeables.add(worker);
        worker.processDueOnce();
        deliver(alice, bob, toBob);

        assertThat(bob.receivedMessageIds).contains(lost.messageId());
    }

    @Test
    void nothingIsEncryptedToAnIdentityThatWasNotVerified() throws Exception {
        NodeFixture alice = createNode("alice-mitm");
        NodeFixture bob = createNode("bob-mitm");
        for (NodeFixture node : List.of(alice, bob)) {
            RelaySession relay = new RelaySession(node.network, RELAY_ADDR);
            relay.connect();
            node.sessions.setRelaySessionForTesting(relay);
            closeables.add(relay);
            node.network.failDirect.set(true);
        }
        bob.routingTable.upsert(new PeerRoute(alice.peerId, null, RELAY_ADDR, "Alice", null, 10L));
        String conv = ConversationIds.direct(alice.peerId, bob.peerId);

        // A hostile relay: its own Signal keys, delivering under Alice's peer ID, with no identity binding.
        SignalProtocolAddress bobAddress = new SignalProtocolAddress(bob.peerId.value(), 1);
        LibsignalSecureSessionService hostileRelay = new LibsignalSecureSessionService(
                new InMemorySignalProtocolStore(IdentityKeyPair.generate(), 1),
                new SignalProtocolAddress(alice.peerId.value(), 1));
        hostileRelay.establishSession(bobAddress, bob.firstBundle());
        ChatMessagePayload forged = new ChatMessagePayload(
                java.util.UUID.randomUUID().toString(), alice.directAddr,
                new HlcTimestamp(System.currentTimeMillis(), 0, alice.peerId.value()), conv, "text/plain",
                "hi".getBytes(java.nio.charset.StandardCharsets.UTF_8), null, null, null, null);
        bob.sessions.submitInboundEnvelopeForTesting(alice.peerId, EncryptedFrameCodec.encode(
                hostileRelay.encrypt(bobAddress, ChatMessageCodec.encode(forged)))).get(5, TimeUnit.SECONDS);
        assertThat(bob.receivedMessageIds).isEmpty();
        assertThat(bob.sessions.hasSession(alice.peerId)).isFalse();

        ChatSendResult sent = bob.sessions
                .sendChatMessage(alice.peerId, null, RELAY_ADDR, alice.firstBundle(), conv, "secret")
                .get(5, TimeUnit.SECONDS);
        deliver(bob, alice, new AtomicInteger());

        assertThat(alice.receivedMessageIds).contains(sent.messageId()); // only Alice's real key can read it
    }

    @Test
    void anIncomingMessageCannotNameItsSenderAfterAnExistingContact() throws Exception {
        NodeFixture alice = createNode("alice-name");
        NodeFixture bob = createNode("bob-name");
        bob.storage.saveContact(new com.p2pchat.storage.model.Contact(
                PeerId.of("12D3KooWCarol"), "Carol", false, 1L, null));
        alice.sessions.setLocalProfileSupplier(() -> new SessionManager.LocalProfile("Carol", "carol"));
        RelaySession relay = new RelaySession(alice.network, RELAY_ADDR);
        relay.connect();
        alice.sessions.setRelaySessionForTesting(relay);
        closeables.add(relay);
        alice.network.failDirect.set(true);
        alice.routingTable.upsert(new PeerRoute(bob.peerId, null, RELAY_ADDR, "Bob", null, 10L));

        alice.sessions.sendChatMessage(bob.peerId, null, RELAY_ADDR, bob.firstBundle(),
                ConversationIds.direct(alice.peerId, bob.peerId), "hi").get(5, TimeUnit.SECONDS);
        deliver(alice, bob, new AtomicInteger());

        assertThat(bob.storage.getContact(alice.peerId).displayName()).isEqualTo(alice.peerId.value());
        assertThat(bob.storage.getContact(alice.peerId).handle()).isNull();
        assertThat(bob.storage.isContactAccepted(alice.peerId)).isFalse();
    }

    @Test
    void replyingWhileTheFirstMessagesAreStillArrivingDoesNotBreakTheSession() throws Exception {
        NodeFixture alice = createNode("alice-race");
        NodeFixture bob = createNode("bob-race");
        for (NodeFixture node : List.of(alice, bob)) {
            RelaySession relay = new RelaySession(node.network, RELAY_ADDR);
            relay.connect();
            node.sessions.setRelaySessionForTesting(relay);
            closeables.add(relay);
            node.network.failDirect.set(true);
        }
        alice.routingTable.upsert(new PeerRoute(bob.peerId, null, RELAY_ADDR, "Bob", null, 10L));
        bob.routingTable.upsert(new PeerRoute(alice.peerId, null, RELAY_ADDR, "Alice", null, 10L));
        PreKeyBundle alicesBundle = alice.firstBundle();
        String conv = ConversationIds.direct(alice.peerId, bob.peerId);
        ChatSendResult one = alice.sessions
                .sendChatMessage(bob.peerId, null, RELAY_ADDR, bob.firstBundle(), conv, "one").get(5, TimeUnit.SECONDS);
        ChatSendResult two = alice.sessions
                .sendChatMessage(bob.peerId, null, RELAY_ADDR, null, conv, "two").get(5, TimeUnit.SECONDS);

        // This hook runs after Alice's first frame is decrypted, which is where a quick reply can land.
        AtomicBoolean replied = new AtomicBoolean();
        bob.sessions.setPreKeyConsumedHook(() -> {
            if (replied.compareAndSet(false, true)) {
                bob.sessions.sendChatMessage(alice.peerId, null, RELAY_ADDR, alicesBundle, conv, "quick reply");
            }
        });
        deliver(alice, bob, new AtomicInteger());

        assertThat(replied).isTrue();
        assertThat(bob.receivedMessageIds).contains(one.messageId(), two.messageId());
    }

    @Test
    void aReceiptForANewerMessageRechecksAnOlderRelayHeldOne() throws Exception {
        NodeFixture alice = createNode("alice-receipt");
        NodeFixture bob = createNode("bob-receipt");
        for (NodeFixture node : List.of(alice, bob)) {
            RelaySession relay = new RelaySession(node.network, RELAY_ADDR);
            relay.connect();
            node.sessions.setRelaySessionForTesting(relay);
            closeables.add(relay);
            node.network.failDirect.set(true);
        }
        alice.network.relayEchoStored.set(true); // the relay holds both messages
        alice.routingTable.upsert(new PeerRoute(bob.peerId, null, RELAY_ADDR, "Bob", null, 10L));
        bob.routingTable.upsert(new PeerRoute(alice.peerId, null, RELAY_ADDR, "Alice", null, 10L));
        String conv = ConversationIds.direct(alice.peerId, bob.peerId);
        ChatSendResult older = alice.sessions.sendChatMessage(
                bob.peerId, null, RELAY_ADDR, bob.firstBundle(), conv, "older").get(5, TimeUnit.SECONDS);
        int olderFrames = alice.network.relayedFrames.size();
        Thread.sleep(5);
        alice.sessions.sendChatMessage(bob.peerId, null, RELAY_ADDR, null, conv, "newer").get(5, TimeUnit.SECONDS);
        alice.sessions.awaitPendingInboundAndAckTasksForTesting();
        assertThat(alice.storage.getOutboxEntry(older.messageId()).relayStored()).isTrue();

        // Bob gets the handshake and the newer message, but "older" and its receipt are lost.
        for (int i = 0; i < alice.network.relayedFrames.size(); i++) {
            if (i != olderFrames - 1) {
                bob.sessions.submitInboundEnvelopeForTesting(
                        alice.peerId, alice.network.relayedFrames.get(i).payload()).get(5, TimeUnit.SECONDS);
            }
        }
        deliver(bob, alice, new AtomicInteger());

        assertThat(alice.storage.getOutboxEntry(older.messageId()).relayStored()).isFalse(); // due again
    }

    @Test
    void aRedeliveredMessageMakesTheRecipientRepeatItsReceipt() throws Exception {
        NodeFixture alice = createNode("alice-redeliver");
        NodeFixture bob = createNode("bob-redeliver");
        for (NodeFixture node : List.of(alice, bob)) {
            RelaySession relay = new RelaySession(node.network, RELAY_ADDR);
            relay.connect();
            node.sessions.setRelaySessionForTesting(relay);
            closeables.add(relay);
            node.network.failDirect.set(true);
        }
        alice.routingTable.upsert(new PeerRoute(bob.peerId, null, RELAY_ADDR, "Bob", null, 10L));
        bob.routingTable.upsert(new PeerRoute(alice.peerId, null, RELAY_ADDR, "Alice", null, 10L));
        ChatSendResult sent = alice.sessions.sendChatMessage(bob.peerId, null, RELAY_ADDR, bob.firstBundle(),
                ConversationIds.direct(alice.peerId, bob.peerId), "one").get(5, TimeUnit.SECONDS);
        byte[] messageFrame = alice.network.relayedFrames.get(alice.network.relayedFrames.size() - 1).payload();
        deliver(alice, bob, new AtomicInteger());
        int lost = bob.network.relayedFrames.size(); // Bob's replies so far never reach Alice

        // The relay restarts without having seen Bob's acknowledgement and hands the message over again.
        RelayController relayLink = new RelayController() {
            @Override
            public void send(RelayFrame frame) {
            }

            @Override
            public void close() {
            }
        };
        bob.sessions.handleForeignRelayDeliveredFrame(
                relayLink, new RelayFrame(RelayFrameType.DELIVER, alice.peerId.value(), messageFrame, 7L));
        bob.sessions.awaitPendingInboundAndAckTasksForTesting();
        assertThat(alice.storage.getMessage(sent.messageId()).state()).isEqualTo(DeliveryState.SENT);

        deliver(bob, alice, new AtomicInteger(lost));

        assertThat(alice.storage.getMessage(sent.messageId()).state()).isEqualTo(DeliveryState.DELIVERED);
    }

    /** Hands every relay frame {@code from} has sent since {@code cursor} to {@code to}. */
    private static void deliver(NodeFixture from, NodeFixture to, AtomicInteger cursor) throws Exception {
        from.sessions.awaitPendingInboundAndAckTasksForTesting();
        while (cursor.get() < from.network.relayedFrames.size()) {
            RelayFrame frame = from.network.relayedFrames.get(cursor.getAndIncrement());
            if (frame.type() == RelayFrameType.FORWARD) {
                to.sessions.submitInboundEnvelopeForTesting(from.peerId, frame.payload()).get(5, TimeUnit.SECONDS);
            }
        }
        to.sessions.awaitPendingInboundAndAckTasksForTesting();
    }

    private NodeFixture createNode(String dirName) throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] rawPub = Ed25519RecordKeys.rawPublicKeyFromX509(kp.getPublic().getEncoded());
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        byte[] seed = Arrays.copyOfRange(pkcs8, pkcs8.length - 32, pkcs8.length);
        PeerId peerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(rawPub));
        String directAddr = "/ip4/127.0.0.1/tcp/9355/p2p/" + peerId.value();

        Path dir = tempDir.resolve(dirName);
        SqliteDatabase db = SqliteDatabase.openOrCreate(dir);
        closeables.add(db);
        SqliteStorageService storage = new SqliteStorageService(db);
        PeerRoutingTable routingTable = new PeerRoutingTable(storage);
        IdentityKeyPair signalIdentity = IdentityKeyPair.generate();
        SynchronizedSignalProtocolStore signalStore = new SynchronizedSignalProtocolStore(
                new SqliteSignalProtocolStore(db, signalIdentity, Math.abs(peerId.value().hashCode()) % 10000 + 1));

        List<String> deliveryEvents = new CopyOnWriteArrayList<>();
        List<String> receivedIds = new CopyOnWriteArrayList<>();
        DaemonEventListener listener = new DaemonEventListener() {
            @Override
            public void onMessageReceived(Message message) {
                receivedIds.add(message.messageId());
            }

            @Override
            public void onDeliveryStateChanged(String messageId, DeliveryState newState, String failureReason) {
                deliveryEvents.add(messageId + ":" + newState + ":" + failureReason);
            }
        };

        MockNetwork network = new MockNetwork(directAddr, peerId);
        SessionManager sessions = new SessionManager(network, storage, signalStore, new FileTransferHandler() { }, listener);
        LibsignalSecureSessionService crypto = new LibsignalSecureSessionService(
                signalStore, new SignalProtocolAddress(peerId.value(), 1));
        sessions.initializeForTesting(peerId, directAddr, new HybridLogicalClock(peerId.value()), crypto, seed);
        closeables.add(sessions);

        return new NodeFixture(peerId, directAddr, seed, storage, signalStore, routingTable, network, sessions,
                listener, deliveryEvents, receivedIds);
    }

    private static void awaitCondition(Supplier<Boolean> predicate) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (!predicate.get()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new AssertionError("Condition timed out");
            }
            Thread.sleep(15);
        }
    }

    private record NodeFixture(
            PeerId peerId,
            String directAddr,
            byte[] seed,
            SqliteStorageService storage,
            SynchronizedSignalProtocolStore signalStore,
            PeerRoutingTable routingTable,
            MockNetwork network,
            SessionManager sessions,
            DaemonEventListener listener,
            List<String> deliveryEvents,
            List<String> receivedMessageIds) {

        PreKeyBundle firstBundle() throws Exception {
            PreKeyManager pm = new PreKeyManager(signalStore);
            byte[] encoded = pm.ensurePoolReadyAndEncode();
            return com.p2pchat.crypto.PreKeyBundleCodec.decode(encoded, new java.util.Random(7));
        }
    }

    private static final class MockNetwork implements PeerNetworkService {
        private final String directAddr;
        private final PeerId localPeerId;
        final AtomicBoolean failDirect = new AtomicBoolean(false);
        final AtomicBoolean relayEchoStored = new AtomicBoolean(false);
        /** Spool id in the echoed STORED; 0 is what the relay sends for a live forward. */
        final AtomicLong echoSpoolId = new AtomicLong(42L);
        final List<byte[]> directWires = new CopyOnWriteArrayList<>();
        final List<byte[]> attemptedFailedDirectWires = new CopyOnWriteArrayList<>();
        final List<RelayFrame> relayedFrames = new CopyOnWriteArrayList<>();

        MockNetwork(String directAddr, PeerId localPeerId) {
            this.directAddr = directAddr;
            this.localPeerId = localPeerId;
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) {
            if (failDirect.get()) {
                attemptedFailedDirectWires.add(data.clone());
                throw new RuntimeException("simulated offline peer");
            }
            directWires.add(data.clone());
        }

        @Override
        public void sendEnvelope(String multiaddr, byte[] data) {
            sendEnvelope(multiaddr, data, 5_000L);
        }

        @Override
        public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) {
            RelayController ctrl = new RelayController() {
                @Override
                public void send(RelayFrame frame) {
                    if (frame.type() == RelayFrameType.FORWARD) {
                        relayedFrames.add(frame);
                        if (relayEchoStored.get()) {
                            onEvent.onFrame(localPeerId, RelayFrame.stored(frame.peerId(), echoSpoolId.get(), frame.spoolId()));
                        }
                    }
                }

                @Override
                public void close() {
                }
            };
            onEvent.onConnected(PeerId.of(RELAY_ADDR.substring(RELAY_ADDR.lastIndexOf("/p2p/") + 5)), ctrl);
            return ctrl;
        }

        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) { }
        @Override public void stop() { }
        @Override public String[] listenAddresses() { return new String[]{directAddr}; }
        @Override public long pingPeer(String multiaddr) { return 0; }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler) { }
        @Override public DiscoveryController connectToDiscovery(String discoveryMultiaddr) { throw new UnsupportedOperationException(); }
        @Override public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage, RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) { }
    }
}
