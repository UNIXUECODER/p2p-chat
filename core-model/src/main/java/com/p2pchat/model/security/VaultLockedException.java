package com.p2pchat.model.security;

/**
 * Thrown when an at-rest key vault requires a passphrase to unlock or when a supplied passphrase
 * or master key fails authenticated decryption.
 */
public final class VaultLockedException extends RuntimeException {

    public VaultLockedException(String message) {
        super(message);
    }

    public VaultLockedException(String message, Throwable cause) {
        super(message, cause);
    }
}
