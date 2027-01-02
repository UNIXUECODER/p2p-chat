package com.p2pchat.network;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** C-5: input cut short at any byte is rejected the same way, never with a buffer or array error. */
class TruncatedInputTest {

    @Test
    void everyTruncationIsRejectedAsAnIllegalArgument() {
        byte[][] samples = {
                RelayFrameCodec.encode(new RelayFrame(RelayFrameType.FORWARD, "12D3KooWPeer", new byte[8], 7L)),
        };
        for (byte[] sample : samples) {
            for (int length = 0; length < sample.length; length++) {
                byte[] cut = Arrays.copyOf(sample, length);
                assertThatThrownBy(() -> RelayFrameCodec.decode(cut))
                        .as("%d of %d bytes", length, sample.length)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void everyTruncatedDiscoveryFrameIsRejectedAsAnIllegalArgument() {
        byte[] sample = DiscoveryFrameCodec.encode(
                new DiscoveryFrame(DiscoveryMessageType.LOOKUP, "12D3KooWPeer", new byte[0]));
        for (int length = 0; length < sample.length; length++) {
            byte[] cut = Arrays.copyOf(sample, length);
            assertThatThrownBy(() -> DiscoveryFrameCodec.decode(cut)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
