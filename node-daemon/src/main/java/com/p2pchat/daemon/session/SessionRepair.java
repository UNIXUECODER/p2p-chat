package com.p2pchat.daemon.session;

import com.p2pchat.model.PeerId;
import com.p2pchat.storage.StorageService;

import java.time.Duration;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Decides when an unreadable message justifies repairing a session, and how often.
 *
 * <p>Anyone able to inject bytes in a peer's name (a hostile relay, say) can trigger a repair, so
 * each action is limited per peer. The limits are persisted: a restart does not reset them.
 */
final class SessionRepair {

    /** Handshake capability meaning "I started this session afresh; resend what I have not confirmed". */
    static final String RESEND_CAPABILITY = "resend-unconfirmed";
    static final Duration REPAIR_COOLDOWN = Duration.ofHours(1);
    static final Duration RESEND_COOLDOWN = Duration.ofMinutes(5);

    /** libsignal errors meaning the session or key needed is missing or no longer matches. */
    private static final Set<String> UNREADABLE = Set.of(
            "NoSessionException", "InvalidMessageException", "InvalidKeyIdException",
            "InvalidKeyException", "LegacyMessageException", "InvalidVersionException",
            "ReusedBaseKeyException");
    /** Normal overlap of resends, and a changed identity, which has its own flow. */
    private static final Set<String> EXPECTED = Set.of("DuplicateMessageException", "UntrustedIdentityException");

    private final StorageService storage;
    private final LongSupplier clock;

    SessionRepair(StorageService storage, LongSupplier clock) {
        this.storage = storage;
        this.clock = clock;
    }

    /** True only for a failed decrypt that a fresh session can fix. */
    static boolean isUnreadable(Throwable error) {
        boolean unreadable = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getSimpleName();
            if (EXPECTED.contains(name)) {
                return false;
            }
            unreadable |= UNREADABLE.contains(name);
        }
        return unreadable;
    }

    /** True, and starts the cooldown, if {@code action} has not run for this peer within it. */
    synchronized boolean tryAcquire(String action, PeerId peer, Duration cooldown) {
        long now = clock.getAsLong();
        String key = key(action, peer);
        String last = storage.getDaemonState(key);
        if (last != null) {
            long elapsed = now - Long.parseLong(last);
            if (elapsed >= 0 && elapsed < cooldown.toMillis()) {
                return false;
            }
        }
        storage.setDaemonState(key, Long.toString(now));
        return true;
    }

    /** Undoes {@link #tryAcquire} after the action could not be carried out. */
    synchronized void release(String action, PeerId peer) {
        storage.setDaemonState(key(action, peer), Long.toString(Long.MIN_VALUE / 2));
    }

    private static String key(String action, PeerId peer) {
        return "session-repair." + action + "." + peer.value();
    }
}
