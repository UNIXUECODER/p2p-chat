package com.p2pchat.filetransfer;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-3c (pre-m6h-hardening-plan.md): the largest chunk a receiver will accept was 8 MiB, but
 * jvm-libp2p's mplex slices every write above 1 MiB, so such a chunk could never arrive as one
 * message. The ceiling is now 1 MiB; the default is unchanged.
 */
class FileChunkerLimitsTest {

    @Test
    void theMaximumChunkSizeIsOneMiBNotEight() {
        assertThat(FileChunker.MAX_CHUNK_SIZE_BYTES).isEqualTo(1024 * 1024);
    }

    @Test
    void theLimitsRemainInternallyConsistent() {
        assertThat(FileChunker.MIN_CHUNK_SIZE_BYTES).isPositive().isLessThan(FileChunker.DEFAULT_CHUNK_SIZE_BYTES);
        assertThat(FileChunker.DEFAULT_CHUNK_SIZE_BYTES).isLessThanOrEqualTo(FileChunker.MAX_CHUNK_SIZE_BYTES);
    }

    @Test
    void theDefaultChunkSizeIsUnchangedAt256KiB() {
        assertThat(FileChunker.DEFAULT_CHUNK_SIZE_BYTES).isEqualTo(256 * 1024);
    }
}
