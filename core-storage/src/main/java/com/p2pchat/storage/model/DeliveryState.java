package com.p2pchat.storage.model;

/**
 * Delivery state of a locally-sent or locally-received message. Matches messages.delivery_state's
 * CHECK constraint.
 *
 * <p><b>F-4 (pre-m6h-hardening-plan.md):</b> declaration order is NOT progress order ({@code
 * FAILED} is declared last), so {@link Enum#ordinal()} must never be used to compare states. Use
 * {@link #rank()}: {@code SENDING < FAILED < SENT < DELIVERED < READ}. A state only ever moves to
 * a strictly higher rank; {@code SqliteStorageService} enforces that in SQL so no caller can bypass it.
 * The single exception is {@code StorageService#expireUnconfirmed} ({@code SENT} to {@code FAILED}).
 */
public enum DeliveryState {
    SENDING,
    SENT,
    DELIVERED,
    READ,
    FAILED;

    /** Progress rank: higher means further along. See the class Javadoc. */
    public int rank() {
        return switch (this) {
            case SENDING -> 0;
            case FAILED -> 1;
            case SENT -> 2;
            case DELIVERED -> 3;
            case READ -> 4;
        };
    }
}
