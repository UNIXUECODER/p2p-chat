package com.p2pchat.filetransfer.wire;

import com.p2pchat.model.wire.WireExtension;
import com.p2pchat.model.wire.WireExtensions;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Wire format, matching core-network's established {@code RelayFrameCodec}/{@code DiscoveryFrameCodec}
 * convention exactly (marker byte + length-prefixed UTF-8 strings + fixed-size fields, "whatever's
 * left is the trailing binary blob"):
 *
 * <pre>
 * FILE_OFFER (marker 6):         [transferId][senderAddress][fileName][8 bytes fileSize]
 *                                 [fileHash][4 bytes chunkSize][4 bytes totalChunks][32 bytes fileKey]
 * FILE_CHUNK_REQUEST (marker 7): [transferId][4 bytes count][count * 4-byte chunk indices]
 * FILE_CHUNK (marker 8):         [transferId][4 bytes chunkIndex][12 bytes nonce]
 *                                 [remaining bytes: ciphertext]
 * </pre>
 *
 * where every {@code [string]} above is {@code [4-byte UTF-8 length][UTF-8 bytes]}, the same
 * convention {@code RelayFrameCodec}/{@code DiscoveryFrameCodec} already use for peer IDs.
 *
 * <p>Marker values reuse docs/architecture-spec.md §6's {@code EnvelopeType} numbering exactly
 * ({@code FILE_OFFER=6}, {@code FILE_CHUNK_REQUEST=7}, {@code FILE_CHUNK=8}).
 *
 * <p>Logic verified standalone — 22 round-trip and edge-case checks (unicode filenames, empty
 * chunk-index arrays, zero-length ciphertext, malformed key/nonce lengths rejected at encode
 * time) — before being wired into any networking. See node-daemon's {@code WireCodecDemoMain}.
 *
 * <p><b>Pre-M6 cleanup pass:</b> marker validation here was already correct (the exhaustive
 * {@code switch} with a {@code default -> throw} below predates this pass). {@link #getString}'s
 * length-prefix read had the same unchecked-allocation gap {@code RelayFrameCodec} had — see
 * that class's own Javadoc for why it matters — fixed the same way here.
 *
 * <p><b>pre-m6h-hardening-plan.md finding B-1:</b> a {@link #PROTOCOL_VERSION} byte now follows
 * the type marker on every message — see {@code core-messaging.wire.ChatMessageCodec}'s
 * identical change and its own Javadoc for why the marker has to stay at index 0 unmoved
 * (nothing here plays the {@code ApplicationMessageRouter} peek role {@code ChatMessageCodec}
 * has to coexist with, but the two codecs share this convention for uniformity, not because
 * this one strictly needs it). {@link #decode} rejects an unrecognized version with {@link
 * UnsupportedProtocolVersionException}, not the generic {@link IllegalArgumentException} every
 * other decode failure here throws.
 */
public final class FileTransferMessageCodec {

    private static final byte FILE_OFFER_MARKER = 6;
    private static final byte FILE_CHUNK_REQUEST_MARKER = 7;
    private static final byte FILE_CHUNK_MARKER = 8;

    private static final byte PROTOCOL_VERSION = 2;

    private static final int FILE_KEY_LENGTH = 32;
    private static final int NONCE_LENGTH = 12;

    private FileTransferMessageCodec() {
    }

    public static byte[] encode(FileTransferMessage message) {
        return encode(message, java.util.List.of());
    }

    public static byte[] encode(FileTransferMessage message, java.util.List<WireExtension> extensions) {
        return switch (message) {
            case FileOfferPayload offer -> encodeOffer(offer, extensions);
            case FileChunkRequestPayload request -> encodeRequest(request, extensions);
            case FileChunkPayload chunk -> encodeChunk(chunk, extensions);
        };
    }

    public static FileTransferMessage decode(byte[] wire) {
        if (wire == null || wire.length < 2) {
            throw new IllegalArgumentException("File-transfer message too short: " + (wire == null ? "null" : wire.length + " bytes"));
        }
        ByteBuffer buf = ByteBuffer.wrap(wire);
        byte marker = buf.get();
        byte version = buf.get();
        if (version != PROTOCOL_VERSION) {
            throw new UnsupportedProtocolVersionException(version, PROTOCOL_VERSION);
        }
        try {
            return switch (marker) {
                case FILE_OFFER_MARKER -> decodeOffer(buf);
                case FILE_CHUNK_REQUEST_MARKER -> decodeRequest(buf);
                case FILE_CHUNK_MARKER -> decodeChunk(buf);
                default -> throw new IllegalArgumentException("Unknown file-transfer message marker: " + marker);
            };
        } catch (java.nio.BufferUnderflowException e) {
            throw new IllegalArgumentException("Truncated file-transfer wire message", e);
        }
    }

    private static byte[] encodeOffer(FileOfferPayload offer, java.util.List<WireExtension> extensions) {
        byte[] transferIdBytes = utf8(offer.transferId());
        byte[] senderAddressBytes = utf8(offer.senderAddress());
        byte[] fileNameBytes = utf8(offer.fileName());
        byte[] fileHashBytes = utf8(offer.fileHash());
        if (offer.fileKey().length != FILE_KEY_LENGTH) {
            throw new IllegalArgumentException("fileKey must be " + FILE_KEY_LENGTH + " bytes, got " + offer.fileKey().length);
        }

        int size = 1 + 1
                + 4 + transferIdBytes.length
                + 4 + senderAddressBytes.length
                + 4 + fileNameBytes.length
                + 8
                + 4 + fileHashBytes.length
                + 4 + 4
                + FILE_KEY_LENGTH
                + WireExtensions.encodedSize(extensions);

        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.put(FILE_OFFER_MARKER);
        buf.put(PROTOCOL_VERSION);
        putString(buf, transferIdBytes);
        putString(buf, senderAddressBytes);
        putString(buf, fileNameBytes);
        buf.putLong(offer.fileSize());
        putString(buf, fileHashBytes);
        buf.putInt(offer.chunkSize());
        buf.putInt(offer.totalChunks());
        buf.put(offer.fileKey());
        WireExtensions.putBlock(buf, extensions);
        return buf.array();
    }

    private static FileOfferPayload decodeOffer(ByteBuffer buf) {
        String transferId = getString(buf);
        String senderAddress = getString(buf);
        String fileName = getString(buf);
        long fileSize = buf.getLong();
        String fileHash = getString(buf);
        int chunkSize = buf.getInt();
        int totalChunks = buf.getInt();
        if (buf.remaining() < FILE_KEY_LENGTH) {
            throw new IllegalArgumentException("Truncated fileKey in offer");
        }
        byte[] fileKey = new byte[FILE_KEY_LENGTH];
        buf.get(fileKey);
        WireExtensions.getBlock(buf, java.util.Set.of());
        WireExtensions.ensureExhausted(buf);
        return new FileOfferPayload(transferId, senderAddress, fileName, fileSize, fileHash, chunkSize, totalChunks, fileKey);
    }

    private static byte[] encodeRequest(FileChunkRequestPayload request, java.util.List<WireExtension> extensions) {
        byte[] transferIdBytes = utf8(request.transferId());
        int[] indices = request.missingChunkIndices();

        int size = 1 + 1 + 4 + transferIdBytes.length + 4 + (indices.length * 4)
                + WireExtensions.encodedSize(extensions);
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.put(FILE_CHUNK_REQUEST_MARKER);
        buf.put(PROTOCOL_VERSION);
        putString(buf, transferIdBytes);
        buf.putInt(indices.length);
        for (int index : indices) {
            buf.putInt(index);
        }
        WireExtensions.putBlock(buf, extensions);
        return buf.array();
    }

    private static FileChunkRequestPayload decodeRequest(ByteBuffer buf) {
        String transferId = getString(buf);
        int count = buf.getInt();
        // Same reasoning as getString's own bounds check (see this class's own Javadoc): count
        // is attacker/corruption-controlled input, and each index consumes 4 bytes, so bound it
        // against what the buffer can actually still supply before allocating.
        if (count < 0 || count > buf.remaining() / 4) {
            throw new IllegalArgumentException(
                    "Malformed chunk-index count: count=" + count + ", remaining=" + buf.remaining());
        }
        int[] indices = new int[count];
        for (int i = 0; i < count; i++) {
            indices[i] = buf.getInt();
        }
        WireExtensions.getBlock(buf, java.util.Set.of());
        WireExtensions.ensureExhausted(buf);
        return new FileChunkRequestPayload(transferId, indices);
    }

    private static byte[] encodeChunk(FileChunkPayload chunk, java.util.List<WireExtension> extensions) {
        byte[] transferIdBytes = utf8(chunk.transferId());
        if (chunk.nonce().length != NONCE_LENGTH) {
            throw new IllegalArgumentException("nonce must be " + NONCE_LENGTH + " bytes, got " + chunk.nonce().length);
        }

        int size = 1 + 1 + 4 + transferIdBytes.length + 4 + NONCE_LENGTH
                + 4 + chunk.ciphertext().length + WireExtensions.encodedSize(extensions);
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.put(FILE_CHUNK_MARKER);
        buf.put(PROTOCOL_VERSION);
        putString(buf, transferIdBytes);
        buf.putInt(chunk.chunkIndex());
        buf.put(chunk.nonce());
        putString(buf, chunk.ciphertext());
        WireExtensions.putBlock(buf, extensions);
        return buf.array();
    }

    private static FileChunkPayload decodeChunk(ByteBuffer buf) {
        String transferId = getString(buf);
        int chunkIndex = buf.getInt();
        if (buf.remaining() < NONCE_LENGTH) {
            throw new IllegalArgumentException("Truncated nonce in file chunk");
        }
        byte[] nonce = new byte[NONCE_LENGTH];
        buf.get(nonce);
        byte[] ciphertext = getBytes(buf);
        WireExtensions.getBlock(buf, java.util.Set.of());
        WireExtensions.ensureExhausted(buf);
        return new FileChunkPayload(transferId, chunkIndex, nonce, ciphertext);
    }

    private static byte[] getBytes(ByteBuffer buf) {
        int length = buf.getInt();
        if (length < 0 || length > buf.remaining()) {
            throw new IllegalArgumentException(
                    "Malformed length-prefixed field: length=" + length + ", remaining=" + buf.remaining());
        }
        byte[] bytes = new byte[length];
        buf.get(bytes);
        return bytes;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void putString(ByteBuffer buf, byte[] utf8Bytes) {
        buf.putInt(utf8Bytes.length);
        buf.put(utf8Bytes);
    }

    private static String getString(ByteBuffer buf) {
        int length = buf.getInt();
        if (length < 0 || length > buf.remaining()) {
            throw new IllegalArgumentException(
                    "Malformed length-prefixed field: length=" + length + ", remaining=" + buf.remaining());
        }
        byte[] bytes = new byte[length];
        buf.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
