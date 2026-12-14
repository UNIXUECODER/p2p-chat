package com.p2pchat.network;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * A single relay frame (see {@link RelayFrameType}, {@link RelayFrameCodec}).
 *
 * <p>Carries {@code long spoolId} alongside {@code peerId} and {@code payload} (F-8c / DR-10):
 * <ul>
 *   <li>{@code DELIVER}: {@code spoolId > 0} identifies the spooled row awaiting {@code ACK};
 *       {@code 0} indicates live non-spooled delivery.</li>
 *   <li>{@code ACK}: {@code spoolId > 0} acknowledges terminal processing to delete the row.</li>
 *   <li>{@code FORWARD}: optional caller tracking ID in {@code spoolId} ({@code 0} if unused)
 *       echoed in {@code STORED.payload} so the sender can correlate {@code STORED} responses.</li>
 *   <li>{@code STORED}: {@code spoolId > 0} is the assigned spool row ID ({@code 0} if forwarded
 *       live); {@code peerId} is the target peer; {@code payload} holds the 8-byte echoed client
 *       tracking ID when non-zero.</li>
 * </ul>
 */
public record RelayFrame(RelayFrameType type, String peerId, byte[] payload, long spoolId) {

    public static final long LIVE_DELIVERY_SPOOL_ID = 0L;

    public RelayFrame {
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(peerId, "peerId must not be null");
        Objects.requireNonNull(payload, "payload must not be null");
        if (spoolId < 0) {
            throw new IllegalArgumentException("spoolId must not be negative: " + spoolId);
        }
        payload = payload.clone();
    }

    public RelayFrame(RelayFrameType type, String peerId, byte[] payload) {
        this(type, peerId, payload, LIVE_DELIVERY_SPOOL_ID);
    }

    public RelayFrame(boolean isForwardRequest, String peerId, byte[] payload) {
        this(isForwardRequest ? RelayFrameType.FORWARD : RelayFrameType.DELIVER,
                peerId, payload, LIVE_DELIVERY_SPOOL_ID);
    }

    public static RelayFrame ack(long spoolId) {
        if (spoolId <= 0) {
            throw new IllegalArgumentException("ACK spoolId must be positive: " + spoolId);
        }
        return new RelayFrame(RelayFrameType.ACK, "", new byte[0], spoolId);
    }

    public static RelayFrame stored(String targetPeerId, long spoolId, long trackingId) {
        byte[] correlation = trackingId > 0
                ? ByteBuffer.allocate(Long.BYTES).putLong(trackingId).array()
                : new byte[0];
        return new RelayFrame(RelayFrameType.STORED, targetPeerId, correlation, spoolId);
    }

    /** Extracts the echoed client tracking ID from a {@code STORED} frame, or {@code 0} if absent. */
    public static long trackingIdOfStored(RelayFrame frame) {
        if (frame.type() != RelayFrameType.STORED || frame.payload.length < Long.BYTES) {
            return 0L;
        }
        return ByteBuffer.wrap(frame.payload).getLong();
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    public boolean isForwardRequest() {
        return type == RelayFrameType.FORWARD;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof RelayFrame other)) {
            return false;
        }
        return type == other.type
                && spoolId == other.spoolId
                && peerId.equals(other.peerId)
                && Arrays.equals(payload, other.payload);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(type, peerId, spoolId) + Arrays.hashCode(payload);
    }
}
