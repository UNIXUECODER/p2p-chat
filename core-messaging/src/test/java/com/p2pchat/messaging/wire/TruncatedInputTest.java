package com.p2pchat.messaging.wire;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** C-5: input cut short at any byte is rejected the same way, never with a buffer or array error. */
class TruncatedInputTest {

    @Test
    void everyTruncationIsRejectedAsAnIllegalArgument() {
        byte[][] samples = {
                ChatMessageCodec.encode(new DeliveryReceiptPayload("conv", "123e4567-e89b-12d3-a456-426614174000"))
        };
        for (byte[] sample : samples) {
            for (int length = 0; length < sample.length; length++) {
                byte[] cut = Arrays.copyOf(sample, length);
                assertThatThrownBy(() -> ChatMessageCodec.decode(cut))
                        .as("%d of %d bytes", length, sample.length)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }
}
