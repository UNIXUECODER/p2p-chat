package com.p2pchat.storage.model;

import com.p2pchat.model.PeerId;

import java.util.Objects;

/**
 * F-8b: persistent retry state for an outbound message in {@code outbox}.
 */
public record OutboxEntry(
        String messageId,
        PeerId targetPeerId,
        int attempts,
        long nextAttemptAt,
        String lastError,
        boolean relayStored,
        int sentResends,
        long createdAt) {

    public OutboxEntry {
        Objects.requireNonNull(messageId, "messageId must not be null");
        Objects.requireNonNull(targetPeerId, "targetPeerId must not be null");
        if (attempts < 0 || sentResends < 0) {
            throw new IllegalArgumentException("attempts and sentResends must be non-negative");
        }
    }
}
