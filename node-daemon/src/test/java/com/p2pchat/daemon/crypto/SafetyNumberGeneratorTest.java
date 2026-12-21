package com.p2pchat.daemon.crypto;

import com.p2pchat.model.PeerId;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SafetyNumberGeneratorTest {

    @Test
    void generatesSymmetric60DigitSafetyNumbersSensitiveToSignalIdentityChanges() {
        PeerId alice = PeerId.of("12D3KooWAlicePeer");
        PeerId bob = PeerId.of("12D3KooWBobPeer");
        byte[] aliceKey = new byte[]{1, 2, 3, 4, 5};
        byte[] bobKey = new byte[]{6, 7, 8, 9, 10};

        SafetyNumberGenerator.SafetyNumber fromAlice =
                SafetyNumberGenerator.generate(alice, aliceKey, bob, bobKey);
        SafetyNumberGenerator.SafetyNumber fromBob =
                SafetyNumberGenerator.generate(bob, bobKey, alice, aliceKey);

        assertThat(fromAlice.signalIdentityBound()).isTrue();
        assertThat(fromAlice.formatted()).isEqualTo(fromBob.formatted());
        assertThat(fromAlice.groups()).hasSize(12).isEqualTo(fromBob.groups());
        assertThat(fromAlice.formatted().replace(" ", "")).hasSize(60).containsOnlyDigits();

        // Any MITM key substitution must change the safety number
        byte[] mitmBobKey = new byte[]{6, 7, 8, 9, 11};
        SafetyNumberGenerator.SafetyNumber mitm =
                SafetyNumberGenerator.generate(alice, aliceKey, bob, mitmBobKey);
        assertThat(mitm.formatted()).isNotEqualTo(fromAlice.formatted());
    }
}
