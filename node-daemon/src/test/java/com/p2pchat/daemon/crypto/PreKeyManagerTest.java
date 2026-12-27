package com.p2pchat.daemon.crypto;

import com.p2pchat.crypto.EncryptedFrame;
import com.p2pchat.crypto.LibsignalSecureSessionService;
import com.p2pchat.crypto.PreKeyBundleCodec;
import com.p2pchat.storage.SqliteDatabase;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.state.KyberPreKeyRecord;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.signal.libsignal.protocol.state.PreKeyRecord;
import org.signal.libsignal.protocol.state.SignedPreKeyRecord;
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore;
import org.signal.libsignal.protocol.util.KeyHelper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PreKeyManagerTest {

    @TempDir
    Path tempDir;

    private SqliteDatabase database;
    private SqliteSignalProtocolStore sqliteStore;
    private SynchronizedSignalProtocolStore syncStore;
    private AtomicLong clockMillis;
    private PreKeyManager manager;

    @BeforeEach
    void setUp() throws Exception {
        database = SqliteDatabase.openOrCreate(tempDir);
        IdentityKeyPair identity = IdentityKeyPair.generate();
        int regId = KeyHelper.generateRegistrationId(false);
        clockMillis = new AtomicLong(1_000_000L);
        sqliteStore = new SqliteSignalProtocolStore(database, identity, regId, clockMillis::get);
        syncStore = new SynchronizedSignalProtocolStore(sqliteStore);
        manager = new PreKeyManager(
                syncStore,
                clockMillis::get,
                PreKeyManager.DEFAULT_POOL_SIZE,
                PreKeyManager.DEFAULT_LOW_WATER_MARK,
                PreKeyManager.DEFAULT_REPLENISH_COOLDOWN,
                PreKeyManager.DEFAULT_ROTATION_INTERVAL,
                PreKeyManager.DEFAULT_RETENTION_AGE,
                new Random(42));
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (database != null) {
            database.close();
        }
    }

    @Test
    void bootstrapsPoolOf20AndSupportsFiveDistinctFirstContactSendersWithoutKeyAccumulation() throws Exception {
        byte[] poolBytes = manager.ensurePoolReadyAndEncode();

        assertThat(syncStore.countPreKeys()).isEqualTo(20);
        assertThat(syncStore.loadSignedPreKeys()).hasSize(1);
        assertThat(syncStore.loadKyberPreKeys()).hasSize(1);

        int initialSignedId = syncStore.loadSignedPreKeys().get(0).getId();
        int initialKyberId = syncStore.loadKyberPreKeys().get(0).getId();

        // Repeated republishes with intact pool must add zero new prekey rows (A-4g #7).
        for (int i = 0; i < 10; i++) {
            manager.ensurePoolReadyAndEncode();
        }
        assertThat(syncStore.countPreKeys()).isEqualTo(20);
        assertThat(syncStore.loadSignedPreKeys()).extracting(SignedPreKeyRecord::getId).containsExactly(initialSignedId);
        assertThat(syncStore.loadKyberPreKeys()).extracting(KyberPreKeyRecord::getId).containsExactly(initialKyberId);

        SignalProtocolAddress bobAddress = new SignalProtocolAddress("bob", 1);
        LibsignalSecureSessionService bobSessionService = new LibsignalSecureSessionService(syncStore, bobAddress);
        Random picker = new Random(99);
        Set<Integer> consumedOpks = new HashSet<>();

        for (int s = 1; s <= 5; s++) {
            InMemorySignalProtocolStore senderStore = new InMemorySignalProtocolStore(
                    IdentityKeyPair.generate(), KeyHelper.generateRegistrationId(false));
            SignalProtocolAddress senderAddress = new SignalProtocolAddress("sender-" + s, 1);
            LibsignalSecureSessionService senderSessionService =
                    new LibsignalSecureSessionService(senderStore, senderAddress);

            PreKeyBundle selected = PreKeyBundleCodec.decode(poolBytes, picker);
            consumedOpks.add(selected.getPreKeyId()); // may repeat, as real senders' picks can

            senderSessionService.establishSession(bobAddress, selected);

            EncryptedFrame frame = senderSessionService.encrypt(
                    bobAddress, ("hello-" + s).getBytes(StandardCharsets.UTF_8));
            assertThat(frame.isPreKeyMessage()).isTrue();
            byte[] decrypted = bobSessionService.decrypt(senderAddress, frame);
            assertThat(new String(decrypted, StandardCharsets.UTF_8)).isEqualTo("hello-" + s);
        }

        assertThat(syncStore.countPreKeys()).isEqualTo(20 - consumedOpks.size());
    }

    @Test
    void aSecondSenderWhoPickedAUsedKeyGetsThroughUntilTheKeyIsPurged() throws Exception {
        PreKeyBundle shared = PreKeyBundleCodec.decode(manager.ensurePoolReadyAndEncode(), new Random(7));
        SignalProtocolAddress bobAddress = new SignalProtocolAddress("bob", 1);
        LibsignalSecureSessionService bob = new LibsignalSecureSessionService(syncStore, bobAddress);

        sendFirstMessage(bob, bobAddress, shared, "first");
        assertThat(syncStore.countPreKeys()).isEqualTo(19);

        clockMillis.addAndGet(Duration.ofDays(13).toMillis());
        manager.ensurePoolReadyAndEncode();
        sendFirstMessage(bob, bobAddress, shared, "second");

        clockMillis.addAndGet(Duration.ofDays(1).toMillis());
        manager.ensurePoolReadyAndEncode();
        assertThatThrownBy(() -> sendFirstMessage(bob, bobAddress, shared, "third"))
                .isInstanceOf(Exception.class);
    }

    private static void sendFirstMessage(LibsignalSecureSessionService recipient, SignalProtocolAddress recipientAddress,
                                         PreKeyBundle bundle, String name) throws Exception {
        SignalProtocolAddress senderAddress = new SignalProtocolAddress(name, 1);
        LibsignalSecureSessionService sender = new LibsignalSecureSessionService(
                new InMemorySignalProtocolStore(IdentityKeyPair.generate(), KeyHelper.generateRegistrationId(false)),
                senderAddress);
        sender.establishSession(recipientAddress, bundle);
        EncryptedFrame frame = sender.encrypt(recipientAddress, name.getBytes(StandardCharsets.UTF_8));
        assertThat(new String(recipient.decrypt(senderAddress, frame), StandardCharsets.UTF_8)).isEqualTo(name);
    }

    @Test
    void aUsedOneTimeKeyTriggersExactlyOneRepublishLongBeforeTheLowWaterMark() {
        manager.ensurePoolReadyAndEncode();
        AtomicInteger publishRequests = new AtomicInteger();

        manager.onPreKeyMessage(publishRequests::incrementAndGet);
        assertThat(publishRequests.get()).isZero(); // nothing used

        syncStore.removePreKey(syncStore.loadPreKeys().get(0).getId());
        manager.onPreKeyMessage(publishRequests::incrementAndGet);
        assertThat(publishRequests.get()).isEqualTo(1);

        manager.ensurePoolReadyAndEncode(); // what the publisher does
        manager.onPreKeyMessage(publishRequests::incrementAndGet);
        assertThat(publishRequests.get()).isEqualTo(1);
    }

    @Test
    void aRefillThatRestoresTheSameCountStillAsksForARepublish() {
        manager.ensurePoolReadyAndEncode();
        clockMillis.addAndGet(PreKeyManager.DEFAULT_REPLENISH_COOLDOWN.toMillis());
        AtomicInteger publishRequests = new AtomicInteger();
        syncStore.loadPreKeys().stream().limit(16).toList().forEach(k -> syncStore.removePreKey(k.getId()));

        manager.onPreKeyMessage(publishRequests::incrementAndGet);

        assertThat(syncStore.countPreKeys()).isEqualTo(20);
        assertThat(publishRequests.get()).isEqualTo(1);
    }

    @Test
    void lowWaterMarkReplenishesToPoolSizeAndCooldownRateLimitsPublishRequests() {
        manager.ensurePoolReadyAndEncode();
        assertThat(syncStore.countPreKeys()).isEqualTo(20);

        AtomicInteger publishRequests = new AtomicInteger();

        // Remove 15 OPKs -> 5 remaining (still AT lowWaterMark, not below): no replenish yet.
        List<PreKeyRecord> initial = syncStore.loadPreKeys();
        for (int i = 0; i < 15; i++) {
            syncStore.removePreKey(initial.get(i).getId());
        }
        assertThat(syncStore.countPreKeys()).isEqualTo(5);
        assertThat(manager.maybeReplenishAfterConsume(publishRequests::incrementAndGet)).isFalse();
        assertThat(publishRequests.get()).isZero();

        // Remove 1 more -> 4 remaining (< lowWaterMark = 5), within 10-min cooldown: throttled.
        syncStore.removePreKey(initial.get(15).getId());
        assertThat(syncStore.countPreKeys()).isEqualTo(4);
        clockMillis.addAndGet(Duration.ofMinutes(5).toMillis());
        assertThat(manager.maybeReplenishAfterConsume(publishRequests::incrementAndGet)).isFalse();
        assertThat(syncStore.countPreKeys()).isEqualTo(4);
        assertThat(publishRequests.get()).isZero();

        // Advance past 10-minute cooldown: refills 4 -> 20 and triggers 1 publish request.
        clockMillis.addAndGet(Duration.ofMinutes(5).toMillis());
        assertThat(manager.maybeReplenishAfterConsume(publishRequests::incrementAndGet)).isTrue();
        assertThat(syncStore.countPreKeys()).isEqualTo(20);
        assertThat(publishRequests.get()).isEqualTo(1);

        // Drain immediately again inside the new cooldown window -> rate-limited until cooldown expires.
        List<PreKeyRecord> refilled = syncStore.loadPreKeys();
        for (int i = 0; i < 17; i++) {
            syncStore.removePreKey(refilled.get(i).getId());
        }
        assertThat(syncStore.countPreKeys()).isEqualTo(3);
        clockMillis.addAndGet(Duration.ofMinutes(3).toMillis());
        assertThat(manager.maybeReplenishAfterConsume(publishRequests::incrementAndGet)).isFalse();
        assertThat(publishRequests.get()).isEqualTo(1);
    }

    @Test
    void rotatesSignedAndKyberPreKeysAfter7DaysAndPrunesRetiredKeysAfter30Days() {
        manager.ensurePoolReadyAndEncode();
        int initialSignedId = syncStore.loadSignedPreKeys().get(0).getId();
        int initialKyberId = syncStore.loadKyberPreKeys().get(0).getId();

        // Before 7 days: keep active signed & Kyber keys unchanged.
        clockMillis.addAndGet(Duration.ofDays(6).plusHours(23).toMillis());
        manager.ensurePoolReadyAndEncode();
        assertThat(syncStore.loadSignedPreKeys()).extracting(SignedPreKeyRecord::getId).containsExactly(initialSignedId);
        assertThat(syncStore.loadKyberPreKeys()).extracting(KyberPreKeyRecord::getId).containsExactly(initialKyberId);

        // At 7 days: rotate to new signed/Kyber keys while retaining previous ones (< 30 days).
        clockMillis.addAndGet(Duration.ofHours(1).toMillis());
        manager.ensurePoolReadyAndEncode();
        assertThat(syncStore.loadSignedPreKeys()).hasSize(2);
        assertThat(syncStore.loadKyberPreKeys()).hasSize(2);
        assertThat(syncStore.containsSignedPreKey(initialSignedId)).isTrue();
        assertThat(syncStore.containsKyberPreKey(initialKyberId)).isTrue();

        int rotatedSignedId = syncStore.loadSignedPreKeys().stream()
                .map(SignedPreKeyRecord::getId)
                .filter(id -> id != initialSignedId)
                .findFirst().orElseThrow();
        int rotatedKyberId = syncStore.loadKyberPreKeys().stream()
                .map(KyberPreKeyRecord::getId)
                .filter(id -> id != initialKyberId)
                .findFirst().orElseThrow();

        // Advance to 30 days after initial key creation: old keys pruned, newer active ones kept.
        clockMillis.addAndGet(Duration.ofDays(23).toMillis());
        manager.ensurePoolReadyAndEncode();
        assertThat(syncStore.containsSignedPreKey(initialSignedId)).isFalse();
        assertThat(syncStore.containsKyberPreKey(initialKyberId)).isFalse();
        assertThat(syncStore.containsSignedPreKey(rotatedSignedId)).isTrue();
        assertThat(syncStore.containsKyberPreKey(rotatedKyberId)).isTrue();
    }
}
