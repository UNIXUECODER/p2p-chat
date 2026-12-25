package com.p2pchat.daemon.discovery;

import java.io.IOException;
import java.util.Objects;

/**
 * Thrown by {@link DiscoveryClient#publishAndVerify} when read-after-write verification shows the
 * discovery server did not retain the expected signed record.
 */
public final class DiscoveryPublishRejectedException extends IOException {

    public enum Reason {
        HANDLE_CONFLICT,
        STALE_SEQUENCE,
        NOT_STORED
    }

    private final Reason reason;

    public DiscoveryPublishRejectedException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason must not be null");
    }

    public Reason reason() {
        return reason;
    }
}
