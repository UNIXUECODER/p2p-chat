package com.p2pchat.daemon.crypto;

import org.signal.libsignal.protocol.SignalProtocolAddress;

public interface ProvisionalIdentityStore {

    @FunctionalInterface
    interface ThrowingAction<T, E extends Exception> {
        T get() throws E;
    }

    /**
     * Executes {@code action} on the current thread such that any brand-new identity row inserted by
     * {@code saveIdentity} during the action is persisted immediately with {@code provisional = 1}.
     */
    <T, E extends Exception> T callWithProvisionalNewIdentity(ThrowingAction<T, E> action) throws E;

    /** Returns {@code true} iff an identity row exists for {@code address} with {@code provisional = 1}. */
    boolean isIdentityProvisional(SignalProtocolAddress address);

    /** Marks an existing identity row for {@code address} as provisional ({@code provisional = 1}). */
    void markIdentityProvisional(SignalProtocolAddress address);

    /** Promotes an existing identity row for {@code address} to verified ({@code provisional = 0}). */
    void markIdentityVerified(SignalProtocolAddress address);

    /**
     * Atomically removes {@code address}'s Signal session and identity row ONLY if that identity row
     * is currently provisional ({@code provisional = 1}). Never touches an already-verified identity.
     *
     * @return {@code true} if a provisional identity row was removed
     */
    boolean deleteIdentityAndSessionIfProvisional(SignalProtocolAddress address);

    /**
     * Explicitly removes {@code address}'s pinned Signal identity and session state regardless of
     * provisional status — invoked ONLY by user-authorized {@code contacts.resetSession} after a
     * peer reinstalls or rotates Signal keys.
     */
    default boolean deleteIdentityAndSession(SignalProtocolAddress address) {
        return false;
    }
}
