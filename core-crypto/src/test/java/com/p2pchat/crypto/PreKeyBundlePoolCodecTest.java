package com.p2pchat.crypto;

import org.junit.jupiter.api.Test;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.ecc.ECKeyPair;
import org.signal.libsignal.protocol.kem.KEMKeyPair;
import org.signal.libsignal.protocol.kem.KEMKeyType;
import org.signal.libsignal.protocol.state.KyberPreKeyRecord;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.signal.libsignal.protocol.state.PreKeyRecord;
import org.signal.libsignal.protocol.state.SignedPreKeyRecord;
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore;
import org.signal.libsignal.protocol.util.KeyHelper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PreKeyBundlePoolCodecTest {

    @Test
    void roundTripsPoolAndPermitsMultipleIndependentFirstContactSessions() throws Exception {
        IdentityKeyPair bobIdentity = IdentityKeyPair.generate();
        int bobRegId = KeyHelper.generateRegistrationId(false);
        InMemorySignalProtocolStore bobStore = new InMemorySignalProtocolStore(bobIdentity, bobRegId);

        ECKeyPair spk = ECKeyPair.generate();
        byte[] spkSig = bobIdentity.getPrivateKey().calculateSignature(spk.getPublicKey().serialize());
        bobStore.storeSignedPreKey(101, new SignedPreKeyRecord(101, System.currentTimeMillis(), spk, spkSig));

        KEMKeyPair kyber = KEMKeyPair.generate(KEMKeyType.KYBER_1024);
        byte[] kyberSig = bobIdentity.getPrivateKey().calculateSignature(kyber.getPublicKey().serialize());
        bobStore.storeKyberPreKey(201, new KyberPreKeyRecord(201, System.currentTimeMillis(), kyber, kyberSig));

        List<PreKeyBundlePool.OneTimePreKey> opks = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            ECKeyPair ec = ECKeyPair.generate();
            bobStore.storePreKey(i, new PreKeyRecord(i, ec));
            opks.add(new PreKeyBundlePool.OneTimePreKey(i, ec.getPublicKey().serialize()));
        }

        PreKeyBundlePool pool = new PreKeyBundlePool(
                bobRegId, 1, bobIdentity.getPublicKey().serialize(),
                101, spk.getPublicKey().serialize(), spkSig,
                201, kyber.getPublicKey().serialize(), kyberSig,
                opks);

        byte[] encoded = PreKeyBundlePoolCodec.encode(pool);
        assertThat(encoded.length).isLessThan(16 * 1024);
        assertThat(PreKeyBundlePoolCodec.looksLikePool(encoded)).isTrue();

        PreKeyBundlePool decoded = PreKeyBundlePoolCodec.decode(encoded);
        assertThat(decoded).isEqualTo(pool);

        SignalProtocolAddress bobAddr = new SignalProtocolAddress("bob", 1);
        LibsignalSecureSessionService bobService = new LibsignalSecureSessionService(bobStore, bobAddr);
        Set<Integer> usedOpkIds = new HashSet<>();
        Random deterministic = new Random(7);

        // Five distinct senders fetch the exact same encoded pool and establish sessions.
        for (int s = 1; s <= 5; s++) {
            IdentityKeyPair senderId = IdentityKeyPair.generate();
            InMemorySignalProtocolStore senderStore =
                    new InMemorySignalProtocolStore(senderId, KeyHelper.generateRegistrationId(false));
            SignalProtocolAddress senderAddr = new SignalProtocolAddress("sender-" + s, 1);
            LibsignalSecureSessionService senderService = new LibsignalSecureSessionService(senderStore, senderAddr);

            PreKeyBundle picked = PreKeyBundleCodec.decode(encoded, deterministic);
            while (!usedOpkIds.add(picked.getPreKeyId())) {
                picked = PreKeyBundleCodec.decode(encoded, deterministic);
            }

            senderService.establishSession(bobAddr, picked);

            String greeting = "hello from sender " + s;
            EncryptedFrame frame = senderService.encrypt(bobAddr, greeting.getBytes(StandardCharsets.UTF_8));
            assertThat(frame.isPreKeyMessage()).isTrue();
            byte[] plaintext = bobService.decrypt(senderAddr, frame);
            assertThat(new String(plaintext, StandardCharsets.UTF_8)).isEqualTo(greeting);
        }
    }

    @Test
    void emptyOpkPoolBuildsLastResortPqBundleAndDecryptsCleanly() throws Exception {
        IdentityKeyPair bobIdentity = IdentityKeyPair.generate();
        int bobRegId = KeyHelper.generateRegistrationId(false);
        InMemorySignalProtocolStore bobStore = new InMemorySignalProtocolStore(bobIdentity, bobRegId);

        ECKeyPair spk = ECKeyPair.generate();
        byte[] spkSig = bobIdentity.getPrivateKey().calculateSignature(spk.getPublicKey().serialize());
        bobStore.storeSignedPreKey(1, new SignedPreKeyRecord(1, System.currentTimeMillis(), spk, spkSig));

        KEMKeyPair kyber = KEMKeyPair.generate(KEMKeyType.KYBER_1024);
        byte[] kyberSig = bobIdentity.getPrivateKey().calculateSignature(kyber.getPublicKey().serialize());
        bobStore.storeKyberPreKey(1, new KyberPreKeyRecord(1, System.currentTimeMillis(), kyber, kyberSig));

        PreKeyBundlePool emptyPool = new PreKeyBundlePool(
                bobRegId, 1, bobIdentity.getPublicKey().serialize(),
                1, spk.getPublicKey().serialize(), spkSig,
                1, kyber.getPublicKey().serialize(), kyberSig,
                List.of());

        byte[] encoded = PreKeyBundlePoolCodec.encode(emptyPool);
        PreKeyBundle bundle = PreKeyBundleCodec.decode(encoded, new Random(1));
        assertThat(bundle.getPreKeyId()).isEqualTo(PreKeyBundle.NULL_PRE_KEY_ID);

        SignalProtocolAddress bobAddr = new SignalProtocolAddress("bob", 1);
        SignalProtocolAddress aliceAddr = new SignalProtocolAddress("alice", 1);
        InMemorySignalProtocolStore aliceStore =
                new InMemorySignalProtocolStore(IdentityKeyPair.generate(), KeyHelper.generateRegistrationId(false));
        LibsignalSecureSessionService aliceService = new LibsignalSecureSessionService(aliceStore, aliceAddr);
        LibsignalSecureSessionService bobService = new LibsignalSecureSessionService(bobStore, bobAddr);
        aliceService.establishSession(bobAddr, bundle);
        EncryptedFrame frame = aliceService.encrypt(bobAddr, "last-resort pq".getBytes(StandardCharsets.UTF_8));
        byte[] decrypted = bobService.decrypt(aliceAddr, frame);

        assertThat(new String(decrypted, StandardCharsets.UTF_8)).isEqualTo("last-resort pq");
    }

    @Test
    void rejectsMalformedOrUnsupportedPoolPayload() {
        assertThatThrownBy(() -> PreKeyBundlePoolCodec.decode(new byte[] {'P', 'K', 'P', 99}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("version");
        assertThatThrownBy(() -> PreKeyBundlePoolCodec.decode(new byte[] {0x00, 0x01, 0x02, 0x03}))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
