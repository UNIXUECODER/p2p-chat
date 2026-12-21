package com.p2pchat.model;

/**
 * Shared helper for extracting the {@code /p2p/<peerId>} component from multiaddrs so discovery,
 * relay mismatch checks, and routing code share one implementation.
 */
public final class MultiaddrPeerIds {

    private MultiaddrPeerIds() {
    }

    /** Extracts the terminal peer ID value from {@code /.../p2p/<peerId>...}, or {@code null} if absent/blank. */
    public static String extractPeerIdOrNull(String multiaddr) {
        if (multiaddr == null || multiaddr.isBlank()) {
            return null;
        }
        int marker = multiaddr.lastIndexOf("/p2p/");
        if (marker < 0) {
            return null;
        }
        String tail = multiaddr.substring(marker + "/p2p/".length());
        int nextSlash = tail.indexOf('/');
        String peerId = (nextSlash >= 0 ? tail.substring(0, nextSlash) : tail).trim();
        return peerId.isEmpty() ? null : peerId;
    }

    /**
     * Extracts the relay peer ID from a direct relay multiaddr ({@code /.../p2p/<relayId>}) or a
     * circuit-relay multiaddr ({@code /.../p2p/<relayId>/p2p-circuit/p2p/<targetId>}).
     */
    public static String extractRelayPeerIdOrNull(String multiaddr) {
        if (multiaddr == null || multiaddr.isBlank()) {
            return null;
        }
        int circuitIdx = multiaddr.indexOf("/p2p-circuit");
        String prefix = circuitIdx >= 0 ? multiaddr.substring(0, circuitIdx) : multiaddr;
        return extractPeerIdOrNull(prefix);
    }

    /** Returns true iff both multiaddrs embed relay peer IDs and those relay peer IDs differ. */
    public static boolean isDistinctRelayPeer(String firstMultiaddr, String secondMultiaddr) {
        String first = extractRelayPeerIdOrNull(firstMultiaddr);
        String second = extractRelayPeerIdOrNull(secondMultiaddr);
        return first != null && second != null && !first.equals(second);
    }
}
