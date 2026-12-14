package com.p2pchat.network;

import io.libp2p.core.Stream;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;

/**
 * F-3a (pre-m6h-hardening-plan.md): explicit length-prefixed framing for all custom libp2p
 * stream protocols ({@code [4-byte big-endian length][payload]}).
 *
 * <p>jvm-libp2p's mplex muxer slices any single write above 1 MiB into multiple chunks. Installing
 * Netty's {@link LengthFieldBasedFrameDecoder} and {@link LengthFieldPrepender} in {@code
 * initProtocolStream} lets messages up to {@link #MAX_FRAME_BYTES} (2 MiB) arrive intact as one
 * {@code ByteBuf} callback while resetting oversized streams before allocating frame buffers.
 */
final class StreamFraming {

    static final int MAX_FRAME_BYTES = 2 * 1024 * 1024;
    private static final int LENGTH_FIELD_BYTES = 4;

    private StreamFraming() {
    }

    static void install(Stream stream) {
        stream.pushHandler(new LengthFieldBasedFrameDecoder(
                MAX_FRAME_BYTES + LENGTH_FIELD_BYTES, 0, LENGTH_FIELD_BYTES, 0, LENGTH_FIELD_BYTES, true));
        stream.pushHandler(new LengthFieldPrepender(LENGTH_FIELD_BYTES));
    }

    static void sendFramed(Stream stream, byte[] payload) {
        if (stream == null) {
            throw new IllegalStateException("Stream is not active");
        }
        if (payload.length > MAX_FRAME_BYTES) {
            throw new IllegalArgumentException(
                    "Frame payload exceeds MAX_FRAME_BYTES (" + payload.length + " > " + MAX_FRAME_BYTES + ")");
        }
        stream.writeAndFlush(Unpooled.wrappedBuffer(payload));
    }

    static void resetOnException(Stream stream, String protocolTag, Throwable cause) {
        System.err.println("[" + protocolTag + "] stream error, resetting stream: " + cause);
        if (stream != null) {
            stream.reset();
        }
    }
}
