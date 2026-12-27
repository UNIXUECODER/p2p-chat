package com.p2pchat.daemon.crypto;

import com.p2pchat.crypto.PreKeyBundlePool;
import com.p2pchat.crypto.PreKeyBundlePoolCodec;

import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.libsignal.protocol.ecc.ECKeyPair;
import org.signal.libsignal.protocol.kem.KEMKeyPair;
import org.signal.libsignal.protocol.kem.KEMKeyType;
import org.signal.libsignal.protocol.state.KyberPreKeyRecord;
import org.signal.libsignal.protocol.state.PreKeyRecord;
import org.signal.libsignal.protocol.state.SignedPreKeyRecord;
import org.signal.libsignal.protocol.util.Medium;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.function.LongSupplier;

/**
 * F-9 (pre-m6h-hardening-plan.md §12, DR-1): owns the lifecycle of this daemon's published
 * Signal pre-keys across long-running uptime and restarts:
 * <ul>
 *   <li>Maintains a pool of {@link #DEFAULT_POOL_SIZE} (20) one-time EC pre-keys in SQLite
 *       instead of overwriting with a single fresh OPK on every boot/publish (fixes A-4d).</li>
 *   <li>Tops up the OPK pool when unconsumed keys fall below {@link #DEFAULT_LOW_WATER_MARK} (5),
 *       rate-limited by {@link #DEFAULT_REPLENISH_COOLDOWN} (10 minutes) after bootstrap.</li>
 *   <li>Rotates signed EC pre-keys and Kyber-1024 last-resort pre-keys every
 *       {@link #DEFAULT_ROTATION_INTERVAL} (7 days) and prunes retired keys older than
 *       {@link #DEFAULT_RETENTION_AGE} (30 days).</li>
 * </ul>
 *
 * <p>Thread-safe: coordinated by {@link #lifecycleLock}, keeping storage access beneath
 * {@link SynchronizedSignalProtocolStore}'s monitor (Lock Hierarchy R-1). Never holds locks
 * while invoking external publish callbacks.
 */
public final class PreKeyManager {

    public static final int DEFAULT_POOL_SIZE = 20;
    public static final int DEFAULT_LOW_WATER_MARK = 5;
    public static final Duration DEFAULT_REPLENISH_COOLDOWN = Duration.ofMinutes(10);
    public static final Duration DEFAULT_ROTATION_INTERVAL = Duration.ofDays(7);
    public static final Duration DEFAULT_RETENTION_AGE = Duration.ofDays(30);

    private static final int MAX_PUBLISHED_OPKS = 256;
    /** A used one-time key is kept this long: 7 days in a sender's outbox plus 7 in the relay spool. */
    private static final long CONSUMED_OPK_GRACE_MILLIS = Duration.ofDays(14).toMillis();

    private final ManagedPreKeyStore store;
    private final LongSupplier clock;
    private final int poolSize;
    private final int lowWaterMark;
    private final long replenishCooldownMillis;
    private final long rotationIntervalMillis;
    private final long retentionAgeMillis;
    private final Random random;

    private final Object lifecycleLock = new Object();
    private long lastReplenishAtMillis = Long.MIN_VALUE;
    private int lastEncodedPreKeyCount = -1;

    public PreKeyManager(ManagedPreKeyStore store) {
        this(store, System::currentTimeMillis, DEFAULT_POOL_SIZE, DEFAULT_LOW_WATER_MARK,
                DEFAULT_REPLENISH_COOLDOWN, DEFAULT_ROTATION_INTERVAL, DEFAULT_RETENTION_AGE,
                new SecureRandom());
    }

    public PreKeyManager(
            ManagedPreKeyStore store,
            LongSupplier clock,
            int poolSize,
            int lowWaterMark,
            Duration replenishCooldown,
            Duration rotationInterval,
            Duration retentionAge,
            Random random
    ) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (poolSize <= 0 || poolSize > MAX_PUBLISHED_OPKS) {
            throw new IllegalArgumentException("poolSize must be in 1.." + MAX_PUBLISHED_OPKS + ": " + poolSize);
        }
        if (lowWaterMark < 1 || lowWaterMark > poolSize) {
            throw new IllegalArgumentException("lowWaterMark must be in 1..poolSize (" + poolSize + "): " + lowWaterMark);
        }
        Objects.requireNonNull(replenishCooldown, "replenishCooldown must not be null");
        Objects.requireNonNull(rotationInterval, "rotationInterval must not be null");
        Objects.requireNonNull(retentionAge, "retentionAge must not be null");
        if (replenishCooldown.isNegative() || rotationInterval.isZero() || rotationInterval.isNegative()
                || retentionAge.isNegative()) {
            throw new IllegalArgumentException("durations must be positive/non-negative");
        }
        this.poolSize = poolSize;
        this.lowWaterMark = lowWaterMark;
        this.replenishCooldownMillis = replenishCooldown.toMillis();
        this.rotationIntervalMillis = rotationInterval.toMillis();
        this.retentionAgeMillis = retentionAge.toMillis();
        this.random = Objects.requireNonNull(random, "random must not be null");
    }

    /**
     * Ensures valid active signed/Kyber pre-keys and an intact OPK pool (generating missing keys
     * only when needed, never needlessly on intact polls), prunes retired keys past retention, and
     * encodes the publishable {@link PreKeyBundlePool}.
     */
    public byte[] ensurePoolReadyAndEncode() {
        synchronized (lifecycleLock) {
            long now = clock.getAsLong();

            SignedPreKeyRecord activeSigned = ensureActiveSignedPreKey(now);
            KyberPreKeyRecord activeKyber = ensureActiveKyberPreKey(now);
            pruneExpiredKeys(now, activeSigned.getId(), activeKyber.getId());

            List<PreKeyRecord> existingOpks = store.loadPreKeys();
            if (existingOpks.size() < lowWaterMark && canReplenish(now)) {
                int needed = poolSize - existingOpks.size();
                List<PreKeyRecord> updated = new ArrayList<>(poolSize);
                updated.addAll(existingOpks);
                for (int i = 0; i < needed; i++) {
                    int preKeyId = nextUnusedPreKeyId();
                    PreKeyRecord created = new PreKeyRecord(preKeyId, ECKeyPair.generate());
                    store.storePreKey(preKeyId, created);
                    updated.add(created);
                }
                lastReplenishAtMillis = now;
                existingOpks = updated;
            }

            try {
                int publishCount = Math.min(existingOpks.size(), MAX_PUBLISHED_OPKS);
                List<PreKeyBundlePool.OneTimePreKey> opkDtos = new ArrayList<>(publishCount);
                for (int i = 0; i < publishCount; i++) {
                    PreKeyRecord opk = existingOpks.get(i);
                    opkDtos.add(new PreKeyBundlePool.OneTimePreKey(
                            opk.getId(), opk.getKeyPair().getPublicKey().serialize()));
                }

                PreKeyBundlePool pool = new PreKeyBundlePool(
                        store.getLocalRegistrationId(),
                        1,
                        store.getIdentityKeyPair().getPublicKey().serialize(),
                        activeSigned.getId(),
                        activeSigned.getKeyPair().getPublicKey().serialize(),
                        activeSigned.getSignature(),
                        activeKyber.getId(),
                        activeKyber.getKeyPair().getPublicKey().serialize(),
                        activeKyber.getSignature(),
                        opkDtos);
                byte[] encoded = PreKeyBundlePoolCodec.encode(pool);
                lastEncodedPreKeyCount = existingOpks.size();
                return encoded;
            } catch (InvalidKeyException e) {
                throw new IllegalStateException("Corrupt stored pre-key record", e);
            }
        }
    }

    /**
     * Called after decrypting an inbound {@code PreKeyMessage}. If unconsumed OPKs dipped below the
     * low-water mark and the cooldown window has elapsed, refills the pool to {@code poolSize} and
     * invokes {@code requestPublish} outside locks.
     *
     * @return {@code true} if replenishment (and publish request) fired, {@code false} if intact or cooldown-throttled.
     */
    public boolean maybeReplenishAfterConsume(Runnable requestPublish) {
        boolean replenished = false;
        synchronized (lifecycleLock) {
            int remaining = store.countPreKeys();
            if (remaining < lowWaterMark) {
                long now = clock.getAsLong();
                if (canReplenish(now)) {
                    int needed = poolSize - remaining;
                    for (int i = 0; i < needed; i++) {
                        int preKeyId = nextUnusedPreKeyId();
                        store.storePreKey(preKeyId, new PreKeyRecord(preKeyId, ECKeyPair.generate()));
                    }
                    lastReplenishAtMillis = now;
                    replenished = true;
                }
            }
        }
        if (replenished && requestPublish != null) {
            requestPublish.run();
        }
        return replenished;
    }

    /**
     * Run after each decrypted PreKey message. Replenishes if needed, and asks for a republish
     * whenever the pool differs from the last encoded one, so a used key stops being advertised.
     * A sender holding an older record can still pick a used key.
     */
    public void onPreKeyMessage(Runnable requestPublish) {
        // A refill can bring the count back to the encoded one, so it needs its own signal.
        boolean replenished = maybeReplenishAfterConsume(null);
        boolean stale;
        synchronized (lifecycleLock) {
            stale = store.countPreKeys() != lastEncodedPreKeyCount;
        }
        if (replenished || stale) {
            requestPublish.run();
        }
    }

    private boolean canReplenish(long now) {
        if (lastReplenishAtMillis == Long.MIN_VALUE) {
            return true;
        }
        return (now - lastReplenishAtMillis) >= replenishCooldownMillis;
    }

    private SignedPreKeyRecord ensureActiveSignedPreKey(long now) {
        List<SignedPreKeyRecord> existing = store.loadSignedPreKeys();
        SignedPreKeyRecord latest = existing.stream()
                .max(Comparator.comparingLong(SignedPreKeyRecord::getTimestamp)
                        .thenComparingInt(SignedPreKeyRecord::getId))
                .orElse(null);
        if (latest != null && (now - latest.getTimestamp()) < rotationIntervalMillis) {
            return latest;
        }

        IdentityKeyPair identity = store.getIdentityKeyPair();
        ECKeyPair keyPair = ECKeyPair.generate();
        byte[] signature = identity.getPrivateKey().calculateSignature(keyPair.getPublicKey().serialize());
        int id = nextUnusedSignedPreKeyId();
        SignedPreKeyRecord created = new SignedPreKeyRecord(id, now, keyPair, signature);
        store.storeSignedPreKey(id, created);
        return created;
    }

    private KyberPreKeyRecord ensureActiveKyberPreKey(long now) {
        List<KyberPreKeyRecord> existing = store.loadKyberPreKeys();
        KyberPreKeyRecord latest = existing.stream()
                .max(Comparator.comparingLong(KyberPreKeyRecord::getTimestamp)
                        .thenComparingInt(KyberPreKeyRecord::getId))
                .orElse(null);
        if (latest != null && (now - latest.getTimestamp()) < rotationIntervalMillis) {
            return latest;
        }

        IdentityKeyPair identity = store.getIdentityKeyPair();
        KEMKeyPair keyPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024);
        byte[] signature = identity.getPrivateKey().calculateSignature(keyPair.getPublicKey().serialize());
        int id = nextUnusedKyberPreKeyId();
        KyberPreKeyRecord created = new KyberPreKeyRecord(id, now, keyPair, signature);
        store.storeKyberPreKey(id, created);
        return created;
    }

    private void pruneExpiredKeys(long now, int activeSignedId, int activeKyberId) {
        store.purgeConsumedPreKeys(now - CONSUMED_OPK_GRACE_MILLIS);
        for (SignedPreKeyRecord signed : store.loadSignedPreKeys()) {
            if (signed.getId() != activeSignedId && (now - signed.getTimestamp()) >= retentionAgeMillis) {
                store.removeSignedPreKey(signed.getId());
            }
        }
        for (KyberPreKeyRecord kyber : store.loadKyberPreKeys()) {
            if (kyber.getId() != activeKyberId && (now - kyber.getTimestamp()) >= retentionAgeMillis) {
                store.removeKyberPreKey(kyber.getId());
            }
        }
    }

    private int nextUnusedPreKeyId() {
        for (int attempt = 0; attempt < 1024; attempt++) {
            int candidate = 1 + random.nextInt(Medium.MAX_VALUE - 1);
            if (!store.containsPreKey(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to allocate unused one-time pre-key id");
    }

    private int nextUnusedSignedPreKeyId() {
        for (int attempt = 0; attempt < 1024; attempt++) {
            int candidate = 1 + random.nextInt(Medium.MAX_VALUE - 1);
            if (!store.containsSignedPreKey(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to allocate unused signed pre-key id");
    }

    private int nextUnusedKyberPreKeyId() {
        for (int attempt = 0; attempt < 1024; attempt++) {
            int candidate = 1 + random.nextInt(Medium.MAX_VALUE - 1);
            if (!store.containsKyberPreKey(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to allocate unused Kyber pre-key id");
    }
}
