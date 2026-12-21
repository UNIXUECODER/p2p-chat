package com.p2pchat.discovery;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DiscoveryHandlesTest {

    @Test
    void normalizesValidHandlesAndRejectsMalformedOnes() {
        assertThat(DiscoveryHandles.normalizeHandle("@Alice_99")).isEqualTo("alice_99");
        assertThat(DiscoveryHandles.normalizeHandle("  bob  ")).isEqualTo("bob");

        for (String invalid : List.of("", "ab", "_leading_underscore", "bad-dash", "space here", "a".repeat(33))) {
            assertThatThrownBy(() -> DiscoveryHandles.normalizeHandle(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void verifyAndDecodeHandleVerifiesSignatureDerivesPeerIdAndRejectsRelayHandleSubstitution() throws Exception {
        KeyPair aliceKeys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] alicePub = Ed25519RecordKeys.rawPublicKeyFromX509(aliceKeys.getPublic().getEncoded());
        byte[] aliceSeed = extractSeed(aliceKeys);
        String alicePeerId = Ed25519RecordKeys.peerIdFromRawPublicKey(alicePub);

        long now = 1_700_000_000_000L;
        DiscoveryRecord record = new DiscoveryRecord(
                List.of("/ip4/203.0.113.10/tcp/9300/p2p/" + alicePeerId),
                new byte[]{1, 2, 3},
                "/ip4/198.51.100.1/tcp/9100/p2p/12D3KooWRelayA",
                now + 3_600_000L,
                1L,
                now);

        byte[] signedAlice = DiscoveryRecordCodec.encodeSigned(
                record, alicePub, aliceSeed, DiscoveryHandles.buildExtensions("@Alice_Dev", "Alice Wonderland"));

        DiscoveryRecordCodec.VerifiedDiscoveryRecord verified =
                DiscoveryRecordCodec.verifyAndDecodeHandle(signedAlice, "@alice_dev", now);
        assertThat(verified.peerId().value()).isEqualTo(alicePeerId);
        assertThat(verified.handle()).isEqualTo("alice_dev");
        assertThat(verified.displayName()).isEqualTo("Alice Wonderland");

        // If a malicious relay returns Alice's valid signed record when the client queried @bob, reject!
        assertThatThrownBy(() -> DiscoveryRecordCodec.verifyAndDecodeHandle(signedAlice, "@bob", now))
                .isInstanceOf(DiscoveryRecordException.class)
                .extracting(e -> ((DiscoveryRecordException) e).reason())
                .isEqualTo(DiscoveryRecordException.Reason.PEER_ID_MISMATCH);
    }

    private static byte[] extractSeed(KeyPair kp) throws Exception {
        var kf = java.security.KeyFactory.getInstance("Ed25519");
        return kf.getKeySpec(kp.getPrivate(), java.security.spec.EdECPrivateKeySpec.class).getBytes();
    }
}
