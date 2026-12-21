package com.p2pchat.daemon.session;

/**
 * F-8a: machine-readable failure reasons surfaced when an outbound message cannot be sent or fails
 * locally before leaving the daemon.
 */
public enum SendFailureReason {
    /** No Signal session exists with the remote peer and no PreKeyBundle is available yet. */
    NO_SESSION_NO_BUNDLE,
    /** Signal refused the peer's presented identity key as untrusted/changed (non-retryable automatically). */
    UNTRUSTED_IDENTITY,
    /** Session establishment or payload encryption threw an unexpected cryptographic error. */
    ENCRYPT_FAILED,
    /** Persisting the message or outbox state into SQLite failed. */
    STORAGE,
    /** Both direct dial and active relay delivery returned unreachable (or failed to transport). */
    UNREACHABLE,
    /** Peer is reachable only on a distinct relay and direct dialing failed. */
    RELAY_MISMATCH,
    /** Peer is currently on the local blocklist. */
    PEER_BLOCKED
}
