package com.p2pchat.daemon.rpc;

/**
 * Explicit daemon lifecycle phase exposed over JSON-RPC {@code network.status},
 * {@code vault.status}, and HTTP {@code /health}:
 * <ul>
 *   <li>{@link #UNINITIALIZED}: fresh data directory before {@code identity.create}.
 *   <li>{@link #LOCKED}: existing passphrase-protected key vault awaiting {@code vault.unlock}.
 *   <li>{@link #READY}: unlocked identity, storage, and P2P network runtime active.
 * </ul>
 */
public enum DaemonLifecycleState {
    UNINITIALIZED,
    LOCKED,
    READY
}
