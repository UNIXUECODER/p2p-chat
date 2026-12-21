package com.p2pchat.discovery;

import com.p2pchat.model.wire.WireExtension;

import java.security.Signature;
import java.util.Arrays;
import java.util.List;

/**
 * A {@link DiscoveryRecord} plus the raw Ed25519 public key, signature, and signed DR-7
 * {@link WireExtension}s decoded off the wire before trust verification.
 */
public record SignedDiscoveryRecord(
        DiscoveryRecord record,
        byte[] publicKey,
        byte[] signature,
        byte[] canonicalSignedBytes,
        List<WireExtension> extensions
) {
    public SignedDiscoveryRecord(DiscoveryRecord record, byte[] publicKey, byte[] signature) {
        this(record, publicKey, signature, null, List.of());
    }

    public SignedDiscoveryRecord(
            DiscoveryRecord record,
            byte[] publicKey,
            byte[] signature,
            byte[] canonicalSignedBytes) {
        this(record, publicKey, signature, canonicalSignedBytes, List.of());
    }

    public SignedDiscoveryRecord {
        extensions = extensions == null ? List.of() : List.copyOf(extensions);
    }

    public String derivedPeerId() {
        return Ed25519RecordKeys.peerIdFromRawPublicKey(publicKey);
    }

    /**
     * Verifies the Ed25519 signature over this record's canonical unsigned encoding (including
     * DR-7 trailing extensions inside the signed region).
     */
    public boolean verifySignature() {
        try {
            byte[] canonical = canonicalSignedBytes != null
                    ? canonicalSignedBytes
                    : DiscoveryRecordCodec.encodeCanonicalUnsigned(record, extensions);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(Ed25519RecordKeys.toPublicKey(publicKey));
            verifier.update(canonical);
            return verifier.verify(signature);
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof SignedDiscoveryRecord other)) {
            return false;
        }
        return java.util.Objects.equals(record, other.record)
                && Arrays.equals(publicKey, other.publicKey)
                && Arrays.equals(signature, other.signature)
                && Arrays.equals(canonicalSignedBytes, other.canonicalSignedBytes)
                && java.util.Objects.equals(extensions, other.extensions);
    }

    @Override
    public int hashCode() {
        int result = java.util.Objects.hash(record, extensions);
        result = 31 * result + Arrays.hashCode(publicKey);
        result = 31 * result + Arrays.hashCode(signature);
        result = 31 * result + Arrays.hashCode(canonicalSignedBytes);
        return result;
    }
}
