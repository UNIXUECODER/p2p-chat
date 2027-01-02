package com.p2pchat.filetransfer.wire;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** C-5: input cut short at any byte is rejected the same way, never with a buffer or array error. */
class TruncatedInputTest {

    @Test
    void everyTruncationIsRejectedAsAnIllegalArgument() {
        String id = "123e4567-e89b-12d3-a456-426614174000";
        byte[][] samples = {
                FileTransferMessageCodec.encode(new FileOfferPayload(
                        id, "addr", "f.bin", 3000, "hash", 1024, 3, new byte[32])),
                FileTransferMessageCodec.encode(new FileChunkRequestPayload(id, new int[] {0, 1}))
        };
        for (byte[] sample : samples) {
            for (int length = 0; length < sample.length; length++) {
                byte[] cut = Arrays.copyOf(sample, length);
                assertThatThrownBy(() -> FileTransferMessageCodec.decode(cut))
                        .as("%d of %d bytes", length, sample.length)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }
}
