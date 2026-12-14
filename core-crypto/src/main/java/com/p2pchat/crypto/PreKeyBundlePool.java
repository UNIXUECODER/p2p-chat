package com.p2pchat.crypto;

import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.libsignal.protocol.ecc.ECPublicKey;
import org.signal.libsignal.protocol.kem.KEMPublicKey;
import org.signal.libsignal.protocol.state.PreKeyBundle;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Random;

/**
 * F-9 (pre-m6h-hardening-plan.md / DR-1): a publishable Signal pre-key pool carrying a signed
 * EC prekey, a Kyber-1024 last-resort KEM prekey, and zero or more one-time EC prekeys.
 *
 * <p>A sender selects one OPK at random via {@link #selectBundle(Random)} when assembling a
 * libsignal {@link PreKeyBundle}. If the pool is empty, {@link #selectBundle(Random)} builds a
 * PQ-capable OPK-less bundle using {@link PreKeyBundle#NULL_PRE_KEY_ID} so session setup still
 * succeeds using the Kyber last-resort key and signed EC prekey.
 */
public record PreKeyBundlePool(
        int registrationId,
        int deviceId,
        byte[] identityKey,
        int signedPreKeyId,
        byte[] signedPreKey,
        byte[] signedPreKeySignature,
        int kyberPreKeyId,
        byte[] kyberPreKey,
        byte[] kyberPreKeySignature,
        List<OneTimePreKey> oneTimePreKeys
) {
    public record OneTimePreKey(int preKeyId, byte[] publicKey) {
        public OneTimePreKey {
            Objects.requireNonNull(publicKey, "publicKey must not be null");
            publicKey = publicKey.clone();
        }

        @Override
        public byte[] publicKey() {
            return publicKey.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof OneTimePreKey other
                    && preKeyId == other.preKeyId
                    && Arrays.equals(publicKey, other.publicKey);
        }

        @Override
        public int hashCode() {
            return 31 * preKeyId + Arrays.hashCode(publicKey);
        }
    }

    public PreKeyBundlePool {
        identityKey = Objects.requireNonNull(identityKey, "identityKey").clone();
        signedPreKey = Objects.requireNonNull(signedPreKey, "signedPreKey").clone();
        signedPreKeySignature = Objects.requireNonNull(signedPreKeySignature, "signedPreKeySignature").clone();
        kyberPreKey = Objects.requireNonNull(kyberPreKey, "kyberPreKey").clone();
        kyberPreKeySignature = Objects.requireNonNull(kyberPreKeySignature, "kyberPreKeySignature").clone();
        Objects.requireNonNull(oneTimePreKeys, "oneTimePreKeys must not be null");
        oneTimePreKeys = List.copyOf(oneTimePreKeys);
    }

    @Override
    public byte[] identityKey() {
        return identityKey.clone();
    }

    @Override
    public byte[] signedPreKey() {
        return signedPreKey.clone();
    }

    @Override
    public byte[] signedPreKeySignature() {
        return signedPreKeySignature.clone();
    }

    @Override
    public byte[] kyberPreKey() {
        return kyberPreKey.clone();
    }

    @Override
    public byte[] kyberPreKeySignature() {
        return kyberPreKeySignature.clone();
    }

    public PreKeyBundle selectBundle(Random random) throws InvalidKeyException {
        Objects.requireNonNull(random, "random");
        IdentityKey idKey = new IdentityKey(identityKey);
        ECPublicKey signedPub = new ECPublicKey(signedPreKey);
        KEMPublicKey kyberPub = new KEMPublicKey(kyberPreKey);

        int opkId = PreKeyBundle.NULL_PRE_KEY_ID;
        ECPublicKey opkPub = null;
        if (!oneTimePreKeys.isEmpty()) {
            OneTimePreKey chosen = oneTimePreKeys.get(random.nextInt(oneTimePreKeys.size()));
            opkId = chosen.preKeyId();
            opkPub = new ECPublicKey(chosen.publicKey());
        }

        return new PreKeyBundle(
                registrationId,
                deviceId,
                opkId,
                opkPub,
                signedPreKeyId,
                signedPub,
                signedPreKeySignature,
                idKey,
                kyberPreKeyId,
                kyberPub,
                kyberPreKeySignature);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PreKeyBundlePool other)) return false;
        return registrationId == other.registrationId
                && deviceId == other.deviceId
                && signedPreKeyId == other.signedPreKeyId
                && kyberPreKeyId == other.kyberPreKeyId
                && Arrays.equals(identityKey, other.identityKey)
                && Arrays.equals(signedPreKey, other.signedPreKey)
                && Arrays.equals(signedPreKeySignature, other.signedPreKeySignature)
                && Arrays.equals(kyberPreKey, other.kyberPreKey)
                && Arrays.equals(kyberPreKeySignature, other.kyberPreKeySignature)
                && Objects.equals(oneTimePreKeys, other.oneTimePreKeys);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(registrationId, deviceId, signedPreKeyId, kyberPreKeyId, oneTimePreKeys);
        result = 31 * result + Arrays.hashCode(identityKey);
        result = 31 * result + Arrays.hashCode(signedPreKey);
        result = 31 * result + Arrays.hashCode(signedPreKeySignature);
        result = 31 * result + Arrays.hashCode(kyberPreKey);
        result = 31 * result + Arrays.hashCode(kyberPreKeySignature);
        return result;
    }
}
