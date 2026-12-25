package com.p2pchat.relay;

import java.util.List;

/**
 * Durable backing store for {@link DiscoveryRegistry}, allowing published signed discovery records
 * and {@code @handle} ownership to survive relay restarts.
 */
public interface DiscoveryRecordStore {

    record PersistedRecord(
            String peerId,
            byte[] payload,
            long expiresAtMillis,
            long sequence,
            String handle) {
    }

    List<PersistedRecord> loadActive(long nowMillis);

    void upsert(PersistedRecord record, String evictedPeerId);

    void delete(String peerId);

    int deleteExpired(long nowMillis);
}
