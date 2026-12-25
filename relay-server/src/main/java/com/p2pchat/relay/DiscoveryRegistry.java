package com.p2pchat.relay;

import com.p2pchat.discovery.DiscoveryHandles;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.DiscoveryRecordException;
import com.p2pchat.discovery.SignedDiscoveryRecord;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.DiscoveryRequestHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The relay server's discovery registry (M3c / M6f / F-7b / ADR-0002):
 * validates incoming records ({@link DiscoveryRecordCodec#verifyAndDecode}), enforces payload-size,
 * capacity, and per-publisher rate limits, and evicts expired entries on a schedule as well as at
 * lookup time.
 *
 * <p>Signature checking here is server hygiene against garbage/amplification, never a trust
 * boundary shift — peers must still run client-side verification and sequence rollback checks.
 */
public class DiscoveryRegistry implements DiscoveryRequestHandler, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DiscoveryRegistry.class);

    public static final int DEFAULT_MAX_RECORD_BYTES = 64 * 1024;
    public static final int DEFAULT_MAX_RECORDS = 10_000;
    public static final int DEFAULT_MAX_PUBLISHES_PER_WINDOW = 20;
    public static final Duration DEFAULT_RATE_WINDOW = Duration.ofMinutes(1);
    /** Maximum accepted TTL ahead of {@code now} to prevent immortal records from squatting capacity. */
    public static final Duration DEFAULT_MAX_RECORD_TTL = Duration.ofDays(7);
    /** Forward tolerance for client wall-clock lead relative to the relay's UTC clock. */
    public static final Duration DEFAULT_CLOCK_SKEW_TOLERANCE = Duration.ofHours(2);

    private record StoredRecord(byte[] payload, long expiresAtMillis, long sequence, String handle) {
    }

    private final Map<String, StoredRecord> records = new ConcurrentHashMap<>();
    private final Map<String, String> handleOwners = new ConcurrentHashMap<>();
    private final Object storeGate = new Object();
    private final int maxRecordBytes;
    private final int maxRecords;
    private final long maxRecordTtlMillis;
    private final PublishRateLimiter rateLimiter;
    private final LongSupplier clock;
    private final DiscoveryRecordStore store;
    private final ScheduledExecutorService evictionScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "discovery-eviction");
        thread.setDaemon(true);
        return thread;
    });

    private final AtomicLong rejectedOversizeCount = new AtomicLong();
    private final AtomicLong rejectedRateLimitCount = new AtomicLong();
    private final AtomicLong rejectedInvalidCount = new AtomicLong();
    private final AtomicLong rejectedCapacityCount = new AtomicLong();

    public DiscoveryRegistry() {
        this(DEFAULT_MAX_RECORD_BYTES, DEFAULT_MAX_RECORDS,
                DEFAULT_MAX_PUBLISHES_PER_WINDOW, DEFAULT_RATE_WINDOW, System::currentTimeMillis);
    }

    public DiscoveryRegistry(DiscoveryRecordStore store) {
        this(DEFAULT_MAX_RECORD_BYTES, DEFAULT_MAX_RECORDS,
                DEFAULT_MAX_PUBLISHES_PER_WINDOW, DEFAULT_RATE_WINDOW, DEFAULT_MAX_RECORD_TTL,
                System::currentTimeMillis, store);
    }

    public DiscoveryRegistry(int maxRecordBytes, int maxRecords, int maxPublishesPerWindow,
                             Duration rateWindow, LongSupplier clock) {
        this(maxRecordBytes, maxRecords, maxPublishesPerWindow, rateWindow, DEFAULT_MAX_RECORD_TTL, clock);
    }

    public DiscoveryRegistry(int maxRecordBytes, int maxRecords, int maxPublishesPerWindow,
                             Duration rateWindow, Duration maxRecordTtl, LongSupplier clock) {
        this(maxRecordBytes, maxRecords, maxPublishesPerWindow, rateWindow, maxRecordTtl, clock, null);
    }

    public DiscoveryRegistry(int maxRecordBytes, int maxRecords, int maxPublishesPerWindow,
                             Duration rateWindow, Duration maxRecordTtl, LongSupplier clock,
                             DiscoveryRecordStore store) {
        if (maxRecordBytes < 1 || maxRecords < 1 || maxPublishesPerWindow < 1) {
            throw new IllegalArgumentException("record bounds and publish limit must be positive");
        }
        Objects.requireNonNull(rateWindow, "rateWindow must not be null");
        if (rateWindow.isZero() || rateWindow.isNegative()) {
            throw new IllegalArgumentException("rateWindow must be positive");
        }
        Objects.requireNonNull(maxRecordTtl, "maxRecordTtl must not be null");
        if (maxRecordTtl.isZero() || maxRecordTtl.isNegative()) {
            throw new IllegalArgumentException("maxRecordTtl must be positive");
        }
        this.maxRecordBytes = maxRecordBytes;
        this.maxRecords = maxRecords;
        this.maxRecordTtlMillis = maxRecordTtl.toMillis();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.store = store;
        this.rateLimiter = new PublishRateLimiter(maxPublishesPerWindow, rateWindow.toMillis(), Math.max(1024, maxRecords));
        if (this.store != null) {
            hydrateFromStore();
        }
    }

    private void hydrateFromStore() {
        long now = clock.getAsLong();
        int purged = store.deleteExpired(now);
        List<DiscoveryRecordStore.PersistedRecord> active = store.loadActive(now);
        synchronized (storeGate) {
            for (DiscoveryRecordStore.PersistedRecord row : active) {
                if (records.size() >= maxRecords) {
                    break;
                }
                final SignedDiscoveryRecord signed;
                String claimedHandle;
                try {
                    signed = DiscoveryRecordCodec.verifySignedForPeer(row.payload(), PeerId.of(row.peerId()), now);
                    claimedHandle = DiscoveryHandles.extractHandleOrNull(signed.extensions());
                } catch (DiscoveryRecordException | RuntimeException e) {
                    log.warn("purging invalid persisted discovery record for {}: {}", row.peerId(), e.getMessage());
                    store.delete(row.peerId());
                    continue;
                }
                DiscoveryRecord decoded = signed.record();
                if (claimedHandle != null && handleOwners.containsKey(claimedHandle)) {
                    log.warn("ignoring duplicate persisted handle @{} for {} (already owned by {})",
                            claimedHandle, row.peerId(), handleOwners.get(claimedHandle));
                    claimedHandle = null;
                }
                records.put(row.peerId(), new StoredRecord(
                        row.payload().clone(), decoded.expiresAt(), decoded.sequence(), claimedHandle));
                if (claimedHandle != null) {
                    handleOwners.put(claimedHandle, row.peerId());
                }
            }
        }
        if (!records.isEmpty() || purged > 0) {
            log.info("restored {} active discovery record(s) from store (purged {} expired)",
                    records.size(), purged);
        }
    }

    @Override
    public void onPublish(PeerId publisher, byte[] payload) {
        long now = clock.getAsLong();
        String key = publisher.toString();

        if (!rateLimiter.tryAcquire(key, now)) {
            long total = rejectedRateLimitCount.incrementAndGet();
            log.warn("rate-limited publish from {} (rejectedRateLimit={})", publisher, total);
            return;
        }
        if (payload == null || payload.length == 0 || payload.length > maxRecordBytes) {
            long total = rejectedOversizeCount.incrementAndGet();
            int len = payload == null ? 0 : payload.length;
            log.warn("rejected invalid-size record ({} bytes) from {} (rejectedOversize={})",
                    len, publisher, total);
            return;
        }

        final SignedDiscoveryRecord signed;
        final DiscoveryRecord decoded;
        final String claimedHandle;
        try {
            signed = DiscoveryRecordCodec.verifySignedForPeer(payload, publisher, now);
            decoded = signed.record();
            claimedHandle = DiscoveryHandles.extractHandleOrNull(signed.extensions());
        } catch (DiscoveryRecordException e) {
            long total = rejectedInvalidCount.incrementAndGet();
            log.warn("rejected invalid/forged record from {}: {} (rejectedInvalid={})",
                    publisher, e.reason(), total);
            return;
        }

        if (decoded.expiresAt() - now > maxRecordTtlMillis + DEFAULT_CLOCK_SKEW_TOLERANCE.toMillis()) {
            long total = rejectedInvalidCount.incrementAndGet();
            log.warn("rejected excessive-TTL record from {} (expiresAt={} exceeds maxRecordTtlMs={}; rejectedInvalid={})",
                    publisher, decoded.expiresAt(), maxRecordTtlMillis, total);
            return;
        }

        byte[] copy = payload.clone();
        synchronized (storeGate) {
            String currentOwner = null;
            String evictedOwnerKey = null;
            StoredRecord evictedOwnerRecord = null;
            if (claimedHandle != null) {
                currentOwner = handleOwners.get(claimedHandle);
                if (currentOwner != null && !currentOwner.equals(key)) {
                    StoredRecord ownerRecord = records.get(currentOwner);
                    if (ownerRecord != null && ownerRecord.expiresAtMillis() > now) {
                        long total = rejectedInvalidCount.incrementAndGet();
                        log.warn("rejected handle collision for @{} from {} (owned by {}; rejectedInvalid={})",
                                claimedHandle, publisher, currentOwner, total);
                        return;
                    }
                    if (ownerRecord != null) {
                        evictedOwnerKey = currentOwner;
                        evictedOwnerRecord = ownerRecord;
                    }
                }
            }

            StoredRecord existing = records.get(key);
            if (existing != null && existing.expiresAtMillis() > now && decoded.sequence() < existing.sequence()) {
                long total = rejectedInvalidCount.incrementAndGet();
                log.warn("rejected stale sequence {} < existing {} from {} (rejectedInvalid={})",
                        decoded.sequence(), existing.sequence(), publisher, total);
                return;
            }
            if (existing == null && records.size() >= maxRecords) {
                evictExpired(now);
                if (records.size() >= maxRecords) {
                    long total = rejectedCapacityCount.incrementAndGet();
                    log.warn("registry capacity ({}) reached; rejected publish from {} (rejectedCapacity={})",
                            maxRecords, publisher, total);
                    return;
                }
            }
            if (store != null) {
                store.upsert(
                        new DiscoveryRecordStore.PersistedRecord(
                                key, copy, decoded.expiresAt(), decoded.sequence(), claimedHandle),
                        evictedOwnerKey);
            }
            if (evictedOwnerKey != null) {
                records.remove(evictedOwnerKey, evictedOwnerRecord);
            }
            if (claimedHandle != null && currentOwner != null && !currentOwner.equals(key)) {
                handleOwners.remove(claimedHandle, currentOwner);
            }
            if (existing != null && existing.handle() != null && !existing.handle().equals(claimedHandle)) {
                handleOwners.remove(existing.handle(), key);
            }
            records.put(key, new StoredRecord(copy, decoded.expiresAt(), decoded.sequence(), claimedHandle));
            if (claimedHandle != null) {
                handleOwners.put(claimedHandle, key);
            }
        }
        log.info("published: {}{} ({} bytes, {} record(s) on file)",
                publisher, claimedHandle != null ? " (@" + claimedHandle + ")" : "", copy.length, records.size());
    }

    @Override
    public byte[] onLookup(String targetQuery) {
        if (targetQuery == null || targetQuery.isBlank()) {
            return null;
        }
        String resolvedPeerId = targetQuery;
        String queriedHandle = null;
        if (targetQuery.startsWith("@")) {
            queriedHandle = DiscoveryHandles.normalizeOrNull(targetQuery);
            if (queriedHandle == null) {
                return null;
            }
            resolvedPeerId = handleOwners.get(queriedHandle);
            if (resolvedPeerId == null) {
                log.debug("handle lookup for @{}: not found", queriedHandle);
                return null;
            }
        }

        StoredRecord entry = records.get(resolvedPeerId);
        if (entry == null) {
            if (queriedHandle != null) {
                handleOwners.remove(queriedHandle, resolvedPeerId);
            }
            log.debug("lookup for {}: not found", targetQuery);
            return null;
        }
        long now = clock.getAsLong();
        if (entry.expiresAtMillis() <= now) {
            synchronized (storeGate) {
                if (records.remove(resolvedPeerId, entry)) {
                    if (entry.handle() != null) {
                        handleOwners.remove(entry.handle(), resolvedPeerId);
                    }
                    if (store != null) {
                        try {
                            store.delete(resolvedPeerId);
                        } catch (RuntimeException e) {
                            log.warn("failed to delete expired discovery record for {}", resolvedPeerId, e);
                        }
                    }
                }
            }
            log.debug("lookup for {}: found but expired, evicted", targetQuery);
            return null;
        }
        log.debug("lookup for {}: found", targetQuery);
        return entry.payload().clone();
    }

    /** Removes every stored entry whose {@code expiresAt} has elapsed at or before {@code nowMillis}. */
    public int evictExpired(long nowMillis) {
        int removed = 0;
        synchronized (storeGate) {
            for (var entry : records.entrySet()) {
                StoredRecord value = entry.getValue();
                if (value.expiresAtMillis() <= nowMillis && records.remove(entry.getKey(), value)) {
                    if (value.handle() != null) {
                        handleOwners.remove(value.handle(), entry.getKey());
                    }
                    removed++;
                }
            }
            if (store != null) {
                try {
                    store.deleteExpired(nowMillis);
                } catch (RuntimeException e) {
                    log.warn("failed to purge expired discovery records from store", e);
                }
            }
        }
        return removed;
    }

    /** Schedules periodic eviction of expired records on a daemon thread. */
    public void startPeriodicEviction(Duration interval) {
        long ms = Objects.requireNonNull(interval, "interval must not be null").toMillis();
        if (ms <= 0) {
            throw new IllegalArgumentException("interval must be positive");
        }
        evictionScheduler.scheduleAtFixedRate(() -> {
            try {
                int removed = evictExpired(clock.getAsLong());
                if (removed > 0) {
                    log.info("periodic eviction removed {} expired record(s)", removed);
                }
            } catch (Exception e) {
                log.warn("periodic eviction failed", e);
            }
        }, ms, ms, TimeUnit.MILLISECONDS);
    }

    public int size() {
        return records.size();
    }

    public long rejectedOversizeCount() {
        return rejectedOversizeCount.get();
    }

    public long rejectedRateLimitCount() {
        return rejectedRateLimitCount.get();
    }

    public long rejectedInvalidCount() {
        return rejectedInvalidCount.get();
    }

    public long rejectedCapacityCount() {
        return rejectedCapacityCount.get();
    }

    @Override
    public void close() {
        evictionScheduler.shutdownNow();
    }

    private static final class PublishRateLimiter {
        private final int maxPublishes;
        private final long windowMs;
        private final int maxTrackedPublishers;
        private final Map<String, long[]> windows;

        PublishRateLimiter(int maxPublishes, long windowMs, int maxTrackedPublishers) {
            this.maxPublishes = maxPublishes;
            this.windowMs = windowMs;
            this.maxTrackedPublishers = maxTrackedPublishers;
            this.windows = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
                    return size() > PublishRateLimiter.this.maxTrackedPublishers;
                }
            };
        }

        synchronized boolean tryAcquire(String publisher, long now) {
            long[] state = windows.get(publisher);
            if (state == null || now - state[0] >= windowMs) {
                windows.put(publisher, new long[]{now, 1L});
                return true;
            }
            if (state[1] >= maxPublishes) {
                return false;
            }
            state[1]++;
            return true;
        }
    }
}
