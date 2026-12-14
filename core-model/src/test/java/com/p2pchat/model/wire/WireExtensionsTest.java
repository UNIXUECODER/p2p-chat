package com.p2pchat.model.wire;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WireExtensionsTest {

    @Test
    void emptyBlockRoundTripsInFourBytes() throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(WireExtensions.encodedSize(List.of()));
        WireExtensions.putBlock(buf, List.of());
        assertThat(buf.array()).hasSize(4);

        buf.flip();
        assertThat(WireExtensions.getBlock(buf, Set.of())).isEmpty();
        WireExtensions.ensureExhausted(buf);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WireExtensions.writeBlock(new DataOutputStream(out), List.of());
        assertThat(out.toByteArray()).isEqualTo(buf.array());
        assertThat(WireExtensions.readBlock(
                new DataInputStream(new ByteArrayInputStream(out.toByteArray())), Set.of())).isEmpty();
    }

    @Test
    void unknownNonCriticalExtensionsDecodeAndCriticalOnesRejectUnlessKnown() throws Exception {
        List<WireExtension> nonCritical = List.of(
                new WireExtension(0x0001, "alpha".getBytes()),
                new WireExtension(0x7FFF, new byte[]{1, 2, 3}));
        ByteBuffer buf = ByteBuffer.allocate(WireExtensions.encodedSize(nonCritical));
        WireExtensions.putBlock(buf, nonCritical);
        buf.flip();
        List<WireExtension> decoded = WireExtensions.getBlock(buf, Set.of());
        assertThat(decoded).isEqualTo(nonCritical);

        List<WireExtension> critical = List.of(new WireExtension(0x8000, new byte[]{9}));
        ByteBuffer critBuf = ByteBuffer.allocate(WireExtensions.encodedSize(critical));
        WireExtensions.putBlock(critBuf, critical);

        critBuf.rewind();
        assertThatThrownBy(() -> WireExtensions.getBlock(critBuf, Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("0x8000");

        critBuf.rewind();
        assertThat(WireExtensions.getBlock(critBuf, Set.of(0x8000))).isEqualTo(critical);
    }

    @Test
    void rejectsOversizedOrMalformedBlocks() {
        List<WireExtension> tooLarge = List.of(new WireExtension(1, new byte[WireExtensions.MAX_BLOCK_BYTES]));
        assertThatThrownBy(() -> WireExtensions.encodedSize(tooLarge))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1024");

        ByteBuffer badLen = ByteBuffer.allocate(8);
        badLen.putInt(WireExtensions.MAX_BLOCK_BYTES + 1);
        badLen.putInt(0);
        badLen.flip();
        assertThatThrownBy(() -> WireExtensions.getBlock(badLen, Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed wire extensions block");

        ByteBuffer truncatedEntry = ByteBuffer.allocate(8);
        truncatedEntry.putInt(4);
        truncatedEntry.putShort((short) 0x0001);
        truncatedEntry.putShort((short) 10); // claims 10 bytes inside a 4-byte block
        truncatedEntry.flip();
        assertThatThrownBy(() -> WireExtensions.getBlock(truncatedEntry, Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed wire extension entry length");
    }
}
