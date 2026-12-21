package com.p2pchat.storage.model;

import com.p2pchat.model.PeerId;

import java.util.Objects;

/**
 * Persisted row from {@code blocked_peers} (V008): peers whose inbound traffic is dropped before
 * Signal decryption/OPK consumption and to whom outbound sends are refused.
 */
public record BlockedPeer(PeerId peerId, String reason, long blockedAt) {

    public BlockedPeer {
        Objects.requireNonNull(peerId, "peerId");
    }
}
