package com.p2pchat.messaging.wire;

import java.util.Arrays;
import java.util.Objects;
import java.util.Set;

/**
 * The reply to a {@link HandshakeInitPayload} — same shape, same validation, different direction.
 *
 * @param senderAddress             this node's own dialable multiaddr — never null or empty.
 * @param supportedCapabilities     capability strings supported by the responder — never null.
 * @param identityBindingSignature  optional (nullable) 64-byte Ed25519 signature (F-5) binding the
 *                                  responder's libp2p identity key to its Signal identity key for
 *                                  this initiator.
 */
public record HandshakeResponsePayload(
        String senderAddress,
        Set<String> supportedCapabilities,
        byte[] identityBindingSignature
) implements HandshakeWireMessage {

    public HandshakeResponsePayload(String senderAddress, Set<String> supportedCapabilities) {
        this(senderAddress, supportedCapabilities, null);
    }

    public HandshakeResponsePayload {
        if (senderAddress == null || senderAddress.isEmpty()) {
            throw new IllegalArgumentException("senderAddress must not be null or empty");
        }
        Objects.requireNonNull(supportedCapabilities, "supportedCapabilities");
        for (String capability : supportedCapabilities) {
            if (capability == null || capability.isBlank()) {
                throw new IllegalArgumentException("supportedCapabilities must not contain null/blank entries");
            }
        }
        supportedCapabilities = Set.copyOf(supportedCapabilities);
        if (identityBindingSignature != null) {
            if (identityBindingSignature.length != HandshakeInitPayload.IDENTITY_BINDING_SIGNATURE_BYTES) {
                throw new IllegalArgumentException("identityBindingSignature must be "
                        + HandshakeInitPayload.IDENTITY_BINDING_SIGNATURE_BYTES + " bytes, got "
                        + identityBindingSignature.length);
            }
            identityBindingSignature = identityBindingSignature.clone();
        }
    }

    @Override
    public byte[] identityBindingSignature() {
        return identityBindingSignature != null ? identityBindingSignature.clone() : null;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof HandshakeResponsePayload other)) {
            return false;
        }
        return senderAddress.equals(other.senderAddress)
                && supportedCapabilities.equals(other.supportedCapabilities)
                && Arrays.equals(identityBindingSignature, other.identityBindingSignature);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(senderAddress, supportedCapabilities) + Arrays.hashCode(identityBindingSignature);
    }
}
