package com.p2pchat.daemon.crypto;

import com.p2pchat.model.PeerId;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Generates symmetric 60-digit out-of-band safety numbers (12 groups of 5 digits) binding both
 * peers' canonical libp2p {@link PeerId}s and Signal {@code IdentityKey} public keys via 5,200
 * rounds of SHA-512 per half, sorted lexicographically by {@code PeerId} so Alice and Bob always
 * compute identical digit strings.
 */
public final class SafetyNumberGenerator {

    public static final int ITERATIONS = 5_200;

    public record SafetyNumber(
            String formatted,
            List<String> groups,
            boolean signalIdentityBound) {
    }

    private SafetyNumberGenerator() {
    }

    public static SafetyNumber generate(
            PeerId localPeerId,
            byte[] localSignalIdentityKey,
            PeerId remotePeerId,
            byte[] remoteSignalIdentityKey) {
        Objects.requireNonNull(localPeerId, "localPeerId");
        Objects.requireNonNull(remotePeerId, "remotePeerId");

        boolean signalBound = localSignalIdentityKey != null && remoteSignalIdentityKey != null;
        String halfLocal = computeHalf(localPeerId.value(), signalBound ? localSignalIdentityKey : null);
        String halfRemote = computeHalf(remotePeerId.value(), signalBound ? remoteSignalIdentityKey : null);
        String combined = localPeerId.value().compareTo(remotePeerId.value()) <= 0
                ? halfLocal + halfRemote
                : halfRemote + halfLocal;

        List<String> groups = new ArrayList<>(12);
        StringBuilder formatted = new StringBuilder(71);
        for (int i = 0; i < 60; i += 5) {
            String chunk = combined.substring(i, i + 5);
            groups.add(chunk);
            if (i > 0) {
                formatted.append(' ');
            }
            formatted.append(chunk);
        }
        return new SafetyNumber(formatted.toString(), List.copyOf(groups), signalBound);
    }

    private static String computeHalf(String peerIdValue, byte[] signalIdentityKey) {
        try {
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            byte[] peerBytes = peerIdValue.getBytes(StandardCharsets.UTF_8);
            byte[] seed = signalIdentityKey != null ? signalIdentityKey : new byte[0];
            sha512.update((byte) 0);
            sha512.update((byte) (signalIdentityKey != null ? 1 : 0));
            sha512.update(peerBytes);
            sha512.update(seed);
            byte[] digest = sha512.digest();
            for (int iter = 1; iter < ITERATIONS; iter++) {
                sha512.reset();
                sha512.update(digest);
                sha512.update(peerBytes);
                sha512.update(seed);
                digest = sha512.digest();
            }
            StringBuilder digits = new StringBuilder(30);
            for (int offset = 0; offset < 30; offset += 5) {
                long val = ((long) (digest[offset] & 0xFF) << 32)
                        | ((long) (digest[offset + 1] & 0xFF) << 24)
                        | ((long) (digest[offset + 2] & 0xFF) << 16)
                        | ((long) (digest[offset + 3] & 0xFF) << 8)
                        | ((long) (digest[offset + 4] & 0xFF));
                digits.append(String.format("%05d", Long.remainderUnsigned(val, 100_000L)));
            }
            return digits.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
    }
}
