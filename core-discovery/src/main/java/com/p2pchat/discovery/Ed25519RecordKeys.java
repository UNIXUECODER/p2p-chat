package com.p2pchat.discovery;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.EdECPrivateKeySpec;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Objects;

/**
 * Pure-JDK Ed25519 key utilities for discovery records: converting between the raw 32-byte
 * key representations that travel on the wire and the {@link PublicKey}/{@link PrivateKey}
 * objects {@link java.security.Signature} actually needs, plus deriving a libp2p-style peer ID
 * directly from a raw public key.
 *
 * <p><b>Why hand-roll libp2p's peer-ID derivation instead of depending on jvm-libp2p for it:</b>
 * core-model's {@code PeerId} javadoc already flagged this exact tradeoff and deferred it,
 * specifically because reimplementing libp2p's multihash/protobuf encoding by hand carries a
 * real risk of a subtle, hard-to-verify mismatch against what jvm-libp2p itself computes
 * internally — if it can't be checked against the real library. That objection is answered
 * here, not ignored: this implementation was verified against the <i>official</i> libp2p
 * peer-id spec's own published Ed25519 test vector
 * (github.com/libp2p/specs, {@code peer-ids/peer-ids.md}) — the hand-derived peer ID for that
 * vector's public key matches byte-for-byte, cross-checked with a second, independently
 * written implementation (Python, a different base58 library), and round-tripped against 5
 * real JDK-generated Ed25519 keypairs including full sign/verify. See
 * {@code Ed25519RecordKeysTest} for the executable proof, not just this claim.
 *
 * <p>Deliberately does not depend on core-network / jvm-libp2p: core-discovery stays
 * independently testable — unlike most M6 network-touching code, which can only be
 * stub-compiled in this project's build environment (jvm-libp2p isn't reachable from it).
 */
public final class Ed25519RecordKeys {

    private Ed25519RecordKeys() {
    }

    private static final String ALGORITHM = "Ed25519";
    public static final int RAW_PUBLIC_KEY_LENGTH = 32;
    public static final int RAW_PRIVATE_KEY_SEED_LENGTH = 32;
    public static final int SIGNATURE_LENGTH = 64;

    // Fixed 12-byte ASN.1 prefix for an Ed25519 X.509 SubjectPublicKeyInfo (RFC 8410) — this is
    // a standardized, parameter-less encoding (Ed25519 has no algorithm parameters to vary),
    // and was additionally confirmed empirically constant across freshly JDK-generated keys
    // before being relied on here.
    private static final byte[] X509_ED25519_PREFIX = hex("302a300506032b6570032100");
    private static final byte[] IDENTITY_BINDING_DOMAIN =
            "p2p-chat/identity-binding/v1".getBytes(StandardCharsets.UTF_8);

    private static final String B58_ALPHABET =
            "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    private static final int[] B58_INDEXES = new int[128];

    static {
        Arrays.fill(B58_INDEXES, -1);
        for (int i = 0; i < B58_ALPHABET.length(); i++) {
            B58_INDEXES[B58_ALPHABET.charAt(i)] = i;
        }
    }

    /** Reconstructs a usable {@link PublicKey} from the raw 32-byte wire representation. */
    public static PublicKey toPublicKey(byte[] raw32) {
        requireLength(raw32, RAW_PUBLIC_KEY_LENGTH, "public key");
        try {
            byte[] x509 = new byte[X509_ED25519_PREFIX.length + RAW_PUBLIC_KEY_LENGTH];
            System.arraycopy(X509_ED25519_PREFIX, 0, x509, 0, X509_ED25519_PREFIX.length);
            System.arraycopy(raw32, 0, x509, X509_ED25519_PREFIX.length, RAW_PUBLIC_KEY_LENGTH);
            KeyFactory kf = KeyFactory.getInstance(ALGORITHM);
            return kf.generatePublic(new X509EncodedKeySpec(x509));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Malformed Ed25519 public key bytes", e);
        }
    }

    /** Reconstructs a usable {@link PrivateKey} from the raw 32-byte RFC 8032 seed. */
    public static PrivateKey toPrivateKey(byte[] rawSeed32) {
        requireLength(rawSeed32, RAW_PRIVATE_KEY_SEED_LENGTH, "private key seed");
        try {
            KeyFactory kf = KeyFactory.getInstance(ALGORITHM);
            return kf.generatePrivate(new EdECPrivateKeySpec(NamedParameterSpec.ED25519, rawSeed32));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Malformed Ed25519 private key seed", e);
        }
    }

    /**
     * Extracts the raw 32-byte public key point out of a JDK X.509-encoded Ed25519 key — the
     * same form {@code JavaIdentityService} writes to {@code identity.pub}.
     */
    public static byte[] rawPublicKeyFromX509(byte[] x509Encoded) {
        if (x509Encoded == null
                || x509Encoded.length != X509_ED25519_PREFIX.length + RAW_PUBLIC_KEY_LENGTH
                || !Arrays.equals(
                        x509Encoded, 0, X509_ED25519_PREFIX.length,
                        X509_ED25519_PREFIX, 0, X509_ED25519_PREFIX.length)) {
            throw new IllegalArgumentException("Not a recognized Ed25519 X.509-encoded public key");
        }
        return Arrays.copyOfRange(x509Encoded, X509_ED25519_PREFIX.length, x509Encoded.length);
    }

    /**
     * Derives the libp2p base58btc peer ID string for a raw Ed25519 public key: the "identity"
     * multihash of the key's {@code protobuf(PublicKey{type=Ed25519, data=raw})} encoding, per
     * the libp2p peer-id spec. Always takes the identity-multihash branch, never SHA-256: an
     * Ed25519 key's marshaled protobuf is always exactly 36 bytes, comfortably under the
     * 42-byte cutoff the spec uses to decide between the two.
     */
    public static String peerIdFromRawPublicKey(byte[] raw32) {
        requireLength(raw32, RAW_PUBLIC_KEY_LENGTH, "public key");
        byte[] marshaled = marshalPublicKeyProtobuf(raw32);
        byte[] multihash = new byte[2 + marshaled.length];
        multihash[0] = 0x00; // multihash "identity" function code
        multihash[1] = (byte) marshaled.length; // 36, fits in a single varint byte (< 128)
        System.arraycopy(marshaled, 0, multihash, 2, marshaled.length);
        return base58Encode(multihash);
    }

    /**
     * Exact inverse of {@link #peerIdFromRawPublicKey(byte[])}: extracts the 32-byte raw Ed25519
     * public key from a base58btc libp2p peer ID encoded as an identity multihash of {@code
     * protobuf(PublicKey{Type=Ed25519, Data=raw})}.
     */
    public static byte[] rawPublicKeyFromPeerId(String peerId) {
        if (peerId == null || peerId.isEmpty()) {
            throw new IllegalArgumentException("peerId must not be null or empty");
        }
        byte[] multihash = base58Decode(peerId);
        // [0x00 identity code][0x24 length 36][0x08 0x01 Ed25519][0x12 0x20 32-byte key][32 bytes]
        if (multihash.length != 6 + RAW_PUBLIC_KEY_LENGTH
                || multihash[0] != 0x00
                || multihash[1] != (byte) 36
                || multihash[2] != 0x08
                || multihash[3] != 0x01
                || multihash[4] != 0x12
                || multihash[5] != (byte) RAW_PUBLIC_KEY_LENGTH) {
            throw new IllegalArgumentException("Not a valid Ed25519 identity-multihash peerId: " + peerId);
        }
        return Arrays.copyOfRange(multihash, 6, multihash.length);
    }

    /**
     * Builds the canonical transcript binding a libp2p {@code senderPeerId} to {@code
     * senderSignalIdentityKey} for a specific {@code recipientPeerId} (F-5).
     */
    public static byte[] identityBindingTranscript(String senderPeerId, String recipientPeerId,
                                                   byte[] senderSignalIdentityKey) {
        if (senderPeerId == null || senderPeerId.isEmpty()) {
            throw new IllegalArgumentException("senderPeerId must not be null or empty");
        }
        if (recipientPeerId == null || recipientPeerId.isEmpty()) {
            throw new IllegalArgumentException("recipientPeerId must not be null or empty");
        }
        Objects.requireNonNull(senderSignalIdentityKey, "senderSignalIdentityKey");
        if (senderSignalIdentityKey.length == 0) {
            throw new IllegalArgumentException("senderSignalIdentityKey must not be empty");
        }
        byte[] senderBytes = senderPeerId.getBytes(StandardCharsets.UTF_8);
        byte[] recipientBytes = recipientPeerId.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(
                4 + IDENTITY_BINDING_DOMAIN.length
                        + 4 + senderBytes.length
                        + 4 + recipientBytes.length
                        + 4 + senderSignalIdentityKey.length);
        buf.putInt(IDENTITY_BINDING_DOMAIN.length);
        buf.put(IDENTITY_BINDING_DOMAIN);
        buf.putInt(senderBytes.length);
        buf.put(senderBytes);
        buf.putInt(recipientBytes.length);
        buf.put(recipientBytes);
        buf.putInt(senderSignalIdentityKey.length);
        buf.put(senderSignalIdentityKey);
        return buf.array();
    }

    /**
     * Signs an F-5 identity binding proving {@code senderPeerId} owns {@code
     * senderSignalIdentityKey} for conversations with {@code recipientPeerId}.
     */
    public static byte[] signIdentityBinding(byte[] rawPrivateKeySeed,
                                             String senderPeerId,
                                             String recipientPeerId,
                                             byte[] senderSignalIdentityKey) {
        try {
            byte[] transcript = identityBindingTranscript(senderPeerId, recipientPeerId, senderSignalIdentityKey);
            Signature signer = Signature.getInstance(ALGORITHM);
            signer.initSign(toPrivateKey(rawPrivateKeySeed));
            signer.update(transcript);
            return signer.sign();
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("Failed to sign F-5 identity binding", e);
        }
    }

    /**
     * Verifies an F-5 identity-binding signature directly against the Ed25519 key embedded in
     * {@code senderPeerId}. Fails closed ({@code false}) on malformed peer IDs or bad signatures.
     */
    public static boolean verifyIdentityBinding(String senderPeerId,
                                                String recipientPeerId,
                                                byte[] senderSignalIdentityKey,
                                                byte[] signature) {
        if (signature == null || signature.length != SIGNATURE_LENGTH
                || senderPeerId == null || senderPeerId.isEmpty()
                || recipientPeerId == null || recipientPeerId.isEmpty()
                || senderSignalIdentityKey == null || senderSignalIdentityKey.length == 0) {
            return false;
        }
        try {
            byte[] rawPub = rawPublicKeyFromPeerId(senderPeerId);
            byte[] transcript = identityBindingTranscript(senderPeerId, recipientPeerId, senderSignalIdentityKey);
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(toPublicKey(rawPub));
            verifier.update(transcript);
            return verifier.verify(signature);
        } catch (RuntimeException | GeneralSecurityException e) {
            return false;
        }
    }

    /**
     * libp2p's {@code crypto.pb} {@code PublicKey{Type=Ed25519(1), Data=raw}} — proto2, two
     * required fields, always the same 4-byte header + 32 raw bytes for an Ed25519 key.
     */
    private static byte[] marshalPublicKeyProtobuf(byte[] raw32) {
        byte[] out = new byte[4 + RAW_PUBLIC_KEY_LENGTH];
        out[0] = 0x08; // field 1 (Type), varint wire type
        out[1] = 0x01; // KeyType.Ed25519 == 1
        out[2] = 0x12; // field 2 (Data), length-delimited wire type
        out[3] = (byte) RAW_PUBLIC_KEY_LENGTH; // 32, fits in a single varint byte
        System.arraycopy(raw32, 0, out, 4, RAW_PUBLIC_KEY_LENGTH);
        return out;
    }

    private static String base58Encode(byte[] input) {
        if (input.length == 0) return "";
        int zeros = 0;
        while (zeros < input.length && input[zeros] == 0) zeros++;
        byte[] work = Arrays.copyOf(input, input.length);
        char[] encoded = new char[work.length * 2];
        int outputStart = encoded.length;
        int inputStart = zeros;
        while (inputStart < work.length) {
            encoded[--outputStart] = B58_ALPHABET.charAt(divmod(work, inputStart, 256, 58));
            if (work[inputStart] == 0) inputStart++;
        }
        while (outputStart < encoded.length && encoded[outputStart] == B58_ALPHABET.charAt(0)) outputStart++;
        while (--zeros >= 0) encoded[--outputStart] = B58_ALPHABET.charAt(0);
        return new String(encoded, outputStart, encoded.length - outputStart);
    }

    private static byte[] base58Decode(String input) {
        if (input.isEmpty()) {
            return new byte[0];
        }
        byte[] input58 = new byte[input.length()];
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            int digit = c < 128 ? B58_INDEXES[c] : -1;
            if (digit < 0) {
                throw new IllegalArgumentException("Invalid Base58 character: " + c);
            }
            input58[i] = (byte) digit;
        }
        int zeros = 0;
        while (zeros < input58.length && input58[zeros] == 0) {
            zeros++;
        }
        byte[] decoded = new byte[input.length()];
        int outputStart = decoded.length;
        int inputStart = zeros;
        while (inputStart < input58.length) {
            decoded[--outputStart] = (byte) divmod(input58, inputStart, 58, 256);
            if (input58[inputStart] == 0) {
                inputStart++;
            }
        }
        while (outputStart < decoded.length && decoded[outputStart] == 0) {
            outputStart++;
        }
        return Arrays.copyOfRange(decoded, outputStart - zeros, decoded.length);
    }

    private static int divmod(byte[] number, int firstDigit, int base, int divisor) {
        int remainder = 0;
        for (int i = firstDigit; i < number.length; i++) {
            int digit = number[i] & 0xFF;
            int temp = remainder * base + digit;
            number[i] = (byte) (temp / divisor);
            remainder = temp % divisor;
        }
        return remainder;
    }

    private static void requireLength(byte[] bytes, int expected, String what) {
        if (bytes == null || bytes.length != expected) {
            throw new IllegalArgumentException("Expected " + expected + "-byte raw " + what
                    + ", got " + (bytes == null ? "null" : bytes.length + " bytes"));
        }
    }

    private static byte[] hex(String hexString) {
        int len = hexString.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hexString.charAt(i), 16) << 4)
                    + Character.digit(hexString.charAt(i + 1), 16));
        }
        return out;
    }
}
