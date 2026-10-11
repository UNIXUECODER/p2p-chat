package com.p2pchat.model;

import java.util.Objects;

/**
 * The one place a direct (1:1) conversation id is derived.
 *
 * <p>Before F-4 (pre-m6h-hardening-plan.md) this derivation was copy-pasted into {@code
 * SessionManager}, {@code DefaultFileTransferHandler} and both chat demo Mains. The stated
 * reason for not sharing it — that any shared home would drag libsignal/jvm-libp2p into a class
 * that doesn't otherwise need them — does not apply to this module, which has no dependencies at
 * all (see core-model's build file).
 *
 * <p>The id is symmetric: both parties compute the same value regardless of argument order, which
 * is what lets a receiver derive "which conversation is this?" from the authenticated sender
 * instead of trusting a conversation id a peer put inside a message (hardening rule R-3). The id
 * format is an internal detail, not API: callers should obtain ids from storage, never parse them
 * (F-11b).
 */
public final class ConversationIds {

    private ConversationIds() {
    }

    public static String direct(String peerIdA, String peerIdB) {
        Objects.requireNonNull(peerIdA, "peerIdA");
        Objects.requireNonNull(peerIdB, "peerIdB");
        return peerIdA.compareTo(peerIdB) <= 0
                ? "direct-" + peerIdA + "-" + peerIdB
                : "direct-" + peerIdB + "-" + peerIdA;
    }

    public static String direct(PeerId a, PeerId b) {
        return direct(a.value(), b.value());
    }
}
