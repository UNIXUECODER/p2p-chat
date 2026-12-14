package com.p2pchat.model.wire;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Shared encoder/decoder for DR-7 trailing length-prefixed wire extension blocks ({@code <= 1 KiB}).
 *
 * <p>Wire shape:
 * <pre>
 * [4 bytes] blockLength (0..1024)
 *   repeated while bytes remain in block:
 *     [2 bytes] unsigned type (0x0000..0xFFFF; >= 0x8000 is critical)
 *     [2 bytes] unsigned entryDataLength
 *     [entryDataLength bytes] entryData
 * </pre>
 *
 * <p>Where a codec is signed (e.g., {@code DiscoveryRecordCodec}), this extension block MUST be
 * placed inside the signed byte region so extensions cannot be stripped or injected in transit.
 */
public final class WireExtensions {

    public static final int MAX_BLOCK_BYTES = 1024;
    public static final int EMPTY_BLOCK_WIRE_BYTES = 4;

    private WireExtensions() {
    }

    /** Returns the encoded wire size in bytes (including the 4-byte length prefix) and validates bounds. */
    public static int encodedSize(List<WireExtension> extensions) {
        return 4 + payloadSize(extensions);
    }

    /** Encodes the extension block (including 4-byte length prefix) into {@code buf}. */
    public static void putBlock(ByteBuffer buf, List<WireExtension> extensions) {
        int payloadLen = payloadSize(extensions);
        buf.putInt(payloadLen);
        if (extensions == null || extensions.isEmpty()) {
            return;
        }
        for (WireExtension ext : extensions) {
            byte[] data = ext.data();
            buf.putShort((short) ext.type());
            buf.putShort((short) data.length);
            buf.put(data);
        }
    }

    /** Encodes the extension block (including 4-byte length prefix) onto {@code out}. */
    public static void writeBlock(DataOutputStream out, List<WireExtension> extensions) throws IOException {
        int payloadLen = payloadSize(extensions);
        out.writeInt(payloadLen);
        if (extensions == null || extensions.isEmpty()) {
            return;
        }
        ByteArrayOutputStream entries = new ByteArrayOutputStream(payloadLen);
        DataOutputStream entryOut = new DataOutputStream(entries);
        for (WireExtension ext : extensions) {
            byte[] data = ext.data();
            entryOut.writeShort(ext.type());
            entryOut.writeShort(data.length);
            entryOut.write(data);
        }
        out.write(entries.toByteArray());
    }

    /**
     * Reads the trailing extensions block from {@code buf}, rejecting oversized ({@code > 1024} B),
     * truncated, malformed entries, or unknown critical extensions ({@code type >= 0x8000} not in
     * {@code knownCriticalTypes}).
     */
    public static List<WireExtension> getBlock(ByteBuffer buf, Set<Integer> knownCriticalTypes) {
        if (buf.remaining() < 4) {
            throw new IllegalArgumentException(
                    "Truncated wire extensions block header: remaining=" + buf.remaining());
        }
        int blockLength = buf.getInt();
        if (blockLength < 0 || blockLength > MAX_BLOCK_BYTES || blockLength > buf.remaining()) {
            throw new IllegalArgumentException(
                    "Malformed wire extensions block: length=" + blockLength
                            + ", remaining=" + buf.remaining() + ", max=" + MAX_BLOCK_BYTES);
        }
        if (blockLength == 0) {
            return List.of();
        }
        ByteBuffer sub = buf.slice();
        sub.limit(blockLength);
        buf.position(buf.position() + blockLength);
        return parseEntries(sub, knownCriticalTypes);
    }

    /** Same semantics as {@link #getBlock(ByteBuffer, Set)} for {@link DataInputStream} decoders. */
    public static List<WireExtension> readBlock(DataInputStream in, Set<Integer> knownCriticalTypes) throws IOException {
        int blockLength = in.readInt();
        int available = in.available();
        if (blockLength < 0 || blockLength > MAX_BLOCK_BYTES || blockLength > available) {
            throw new IllegalArgumentException(
                    "Malformed wire extensions block: length=" + blockLength
                            + ", available=" + available + ", max=" + MAX_BLOCK_BYTES);
        }
        if (blockLength == 0) {
            return List.of();
        }
        byte[] raw = new byte[blockLength];
        in.readFully(raw);
        return parseEntries(ByteBuffer.wrap(raw), knownCriticalTypes);
    }

    /** Convenience helper enforcing that no unparsed bytes follow a trailing extensions block. */
    public static void ensureExhausted(ByteBuffer buf) {
        if (buf.hasRemaining()) {
            throw new IllegalArgumentException(
                    "Unexpected trailing bytes after wire extensions block: " + buf.remaining());
        }
    }

    private static int payloadSize(List<WireExtension> extensions) {
        if (extensions == null || extensions.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (WireExtension ext : extensions) {
            Objects.requireNonNull(ext, "Extension list must not contain null");
            total += 4 + ext.data().length;
            if (total > MAX_BLOCK_BYTES) {
                throw new IllegalArgumentException(
                        "Wire extensions block exceeds max " + MAX_BLOCK_BYTES + " bytes: " + total);
            }
        }
        return total;
    }

    private static List<WireExtension> parseEntries(ByteBuffer sub, Set<Integer> knownCriticalTypes) {
        Set<Integer> known = knownCriticalTypes == null ? Set.of() : knownCriticalTypes;
        List<WireExtension> parsed = new ArrayList<>();
        while (sub.hasRemaining()) {
            if (sub.remaining() < 4) {
                throw new IllegalArgumentException(
                        "Truncated wire extension entry header: remaining=" + sub.remaining());
            }
            int type = Short.toUnsignedInt(sub.getShort());
            int dataLen = Short.toUnsignedInt(sub.getShort());
            if (dataLen > sub.remaining()) {
                throw new IllegalArgumentException(
                        "Malformed wire extension entry length: length=" + dataLen
                                + ", remaining=" + sub.remaining());
            }
            byte[] data = new byte[dataLen];
            sub.get(data);
            if (type >= WireExtension.CRITICAL_TYPE_THRESHOLD && !known.contains(type)) {
                throw new IllegalArgumentException(
                        "Unsupported critical wire extension: 0x" + Integer.toHexString(type));
            }
            parsed.add(new WireExtension(type, data));
        }
        return List.copyOf(parsed);
    }
}
