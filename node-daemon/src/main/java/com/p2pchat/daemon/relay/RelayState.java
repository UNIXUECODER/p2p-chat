package com.p2pchat.daemon.relay;

/**
 * A-4f: observable lifecycle states of {@link RelayManager}, exposed in {@code network.status}.
 */
public enum RelayState {
    /** No relays are configured; daemon operates direct-only. */
    NONE_CONFIGURED,
    /** At least one relay is configured and the active session is currently disconnected/connecting. */
    CONNECTING,
    /** Connected to the active primary/persisted relay. */
    CONNECTED,
    /** Connected after failing over away from a continuously unreachable relay. */
    FAILED_OVER
}
