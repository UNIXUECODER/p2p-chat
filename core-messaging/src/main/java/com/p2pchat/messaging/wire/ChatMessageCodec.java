package com.p2pchat.messaging.wire;

import com.p2pchat.messaging.HlcTimestamp;

import com.p2pchat.model.wire.WireExtension;
import com.p2pchat.model.wire.WireExtensions;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Wire format, matching {@code core-filetransfer.wire.FileTransferMessageCodec}'s convention
 * exactly (marker byte + length-prefixed UTF-8 strings + fixed-size fields):
 *
 * <pre>
 * CHAT_MESSAGE (marker 2):      [messageId][senderAddress][hlcTimestamp][conversationId][contentType]
 *                                [4 bytes content length][content bytes]
 *                                [1 byte hasReplyTo][replyToMessageId if hasReplyTo=1]
 * DELIVERY_RECEIPT (marker 3):  [conversationId][messageId]
 * READ_RECEIPT (marker 4):      [conversationId][readUpToHlcTimestamp]
 * </pre>
 *
 * where every {@code [string]} above is {@code [4-byte length][UTF-8 bytes]}, and
 * {@code [hlcTimestamp]}/{@code [readUpToHlcTimestamp]} are the same string form encoded via
 * {@link HlcTimestamp#toString()}, decoded via {@link HlcTimestamp#parse}, not a separately
 * invented binary layout — M5a's round trip is already proven, so M5b builds on it rather than
 * duplicating it.
 *
 * <p>Marker values reuse docs/architecture-spec.md §6's {@code EnvelopeType} numbering exactly
 * ({@code CHAT_MESSAGE=2}, {@code DELIVERY_RECEIPT=3}, {@code READ_RECEIPT=4}), matching M4b's
 * own precedent of reusing that numbering rather than inventing a parallel one.
 *
 * <p>Logic verified standalone before being wired into any networking — see the M5b section of
 * README.md.
 *
 * <p><b>Pre-M6 cleanup pass:</b> marker validation here was already correct (the exhaustive
 * {@code switch} with a {@code default -> throw} below predates this pass). {@link #getBytes}'s
 * length-prefix read had the same unchecked-allocation gap {@code RelayFrameCodec} had — see
 * that class's own Javadoc for why it matters — fixed the same way here.
 *
 * <p><b>pre-m6h-hardening-plan.md finding B-1:</b> a {@link #PROTOCOL_VERSION} byte now follows
 * the type marker on every message (still {@code [marker][version][...]}, not
 * {@code [version][marker][...]} — the marker has to stay at index 0 unmoved, since {@code
 * ApplicationMessageRouter} peeks {@code plaintext[0]} to decide which codec to even call,
 * before either codec's {@code decode()} runs; moving the marker would break that dispatch
 * entirely). {@link #decode} rejects an unrecognized version with {@link
 * UnsupportedProtocolVersionException}, not the generic {@link IllegalArgumentException} every
 * other decode failure here throws — see that exception's own Javadoc for why the distinction
 * matters and why it's still an {@code IllegalArgumentException} subtype.
 */
public final class ChatMessageCodec {

    private static final byte CHAT_MESSAGE_MARKER = 2;
    private static final byte DELIVERY_RECEIPT_MARKER = 3;
    private static final byte READ_RECEIPT_MARKER = 4;

    public static final int EXTENSION_SENDER_HANDLE = 0x0001;
    public static final int EXTENSION_SENDER_DISPLAY_NAME = 0x0002;
    private static final int MAX_DISPLAY_NAME_CODE_POINTS = 64;
    private static final Pattern HANDLE_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_]{2,31}$");

    private static final byte PROTOCOL_VERSION = 2;

    private static final byte NO_REPLY = 0;
    private static final byte HAS_REPLY = 1;
    private static final byte NO_IDENTITY_BINDING = 0;
    private static final byte HAS_IDENTITY_BINDING = 1;

    private ChatMessageCodec() {
    }

    public static byte[] encode(ChatWireMessage message) {
        return encode(message, java.util.List.of());
    }

    public static byte[] encode(ChatWireMessage message, java.util.List<WireExtension> extensions) {
        return switch (message) {
            case ChatMessagePayload chat -> encodeChatMessage(chat, extensions);
            case DeliveryReceiptPayload delivery -> encodeDeliveryReceipt(delivery, extensions);
            case ReadReceiptPayload read -> encodeReadReceipt(read, extensions);
        };
    }

    public static ChatWireMessage decode(byte[] wire) {
        if (wire == null || wire.length < 2) {
            throw new IllegalArgumentException("Chat message too short: " + (wire == null ? "null" : wire.length + " bytes"));
        }
        ByteBuffer buf = ByteBuffer.wrap(wire);
        byte marker = buf.get();
        byte version = buf.get();
        if (version != PROTOCOL_VERSION) {
            throw new UnsupportedProtocolVersionException(version, PROTOCOL_VERSION);
        }
        try {
            return switch (marker) {
                case CHAT_MESSAGE_MARKER -> decodeChatMessage(buf);
                case DELIVERY_RECEIPT_MARKER -> decodeDeliveryReceipt(buf);
                case READ_RECEIPT_MARKER -> decodeReadReceipt(buf);
                default -> throw new IllegalArgumentException("Unknown chat message marker: " + marker);
            };
        } catch (java.nio.BufferUnderflowException e) {
            throw new IllegalArgumentException("Truncated chat wire message", e);
        }
    }

    private static byte[] encodeChatMessage(ChatMessagePayload chat, java.util.List<WireExtension> extensions) {
        byte[] messageIdBytes = utf8(chat.messageId());
        byte[] senderAddressBytes = utf8(chat.senderAddress());
        byte[] hlcBytes = utf8(chat.hlcTimestamp().toString());
        byte[] conversationIdBytes = utf8(chat.conversationId());
        byte[] contentTypeBytes = utf8(chat.contentType());
        byte[] content = chat.content();
        boolean hasReply = chat.replyToMessageId() != null;
        byte[] replyToBytes = hasReply ? utf8(chat.replyToMessageId()) : new byte[0];
        byte[] bindingSig = chat.identityBindingSignature();
        boolean hasBinding = bindingSig != null;
        List<WireExtension> effectiveExtensions = buildProfileExtensions(extensions, chat);

        int size = 1 + 1
                + 4 + messageIdBytes.length
                + 4 + senderAddressBytes.length
                + 4 + hlcBytes.length
                + 4 + conversationIdBytes.length
                + 4 + contentTypeBytes.length
                + 4 + content.length
                + 1
                + (hasReply ? 4 + replyToBytes.length : 0)
                + 1
                + (hasBinding ? ChatMessagePayload.IDENTITY_BINDING_SIGNATURE_BYTES : 0)
                + WireExtensions.encodedSize(effectiveExtensions);

        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.put(CHAT_MESSAGE_MARKER);
        buf.put(PROTOCOL_VERSION);
        putBytes(buf, messageIdBytes);
        putBytes(buf, senderAddressBytes);
        putBytes(buf, hlcBytes);
        putBytes(buf, conversationIdBytes);
        putBytes(buf, contentTypeBytes);
        putBytes(buf, content);
        buf.put(hasReply ? HAS_REPLY : NO_REPLY);
        if (hasReply) {
            putBytes(buf, replyToBytes);
        }
        buf.put(hasBinding ? HAS_IDENTITY_BINDING : NO_IDENTITY_BINDING);
        if (hasBinding) {
            buf.put(bindingSig);
        }
        WireExtensions.putBlock(buf, effectiveExtensions);
        return buf.array();
    }

    private static ChatMessagePayload decodeChatMessage(ByteBuffer buf) {
        String messageId = getString(buf);
        String senderAddress = getString(buf);
        HlcTimestamp hlcTimestamp = HlcTimestamp.parse(getString(buf));
        String conversationId = getString(buf);
        String contentType = getString(buf);
        byte[] content = getBytes(buf);
        if (!buf.hasRemaining()) {
            throw new IllegalArgumentException("Truncated chat message: missing reply flag");
        }
        byte replyFlag = buf.get();
        String replyToMessageId;
        if (replyFlag == HAS_REPLY) {
            replyToMessageId = getString(buf);
        } else if (replyFlag == NO_REPLY) {
            replyToMessageId = null;
        } else {
            throw new IllegalArgumentException("Invalid reply flag: " + replyFlag);
        }
        if (!buf.hasRemaining()) {
            throw new IllegalArgumentException("Truncated chat message: missing identity-binding flag");
        }
        byte bindingFlag = buf.get();
        byte[] bindingSig = null;
        if (bindingFlag == HAS_IDENTITY_BINDING) {
            if (buf.remaining() < ChatMessagePayload.IDENTITY_BINDING_SIGNATURE_BYTES) {
                throw new IllegalArgumentException("Truncated identity-binding signature: remaining=" + buf.remaining());
            }
            bindingSig = new byte[ChatMessagePayload.IDENTITY_BINDING_SIGNATURE_BYTES];
            buf.get(bindingSig);
        } else if (bindingFlag != NO_IDENTITY_BINDING) {
            throw new IllegalArgumentException("Invalid identity-binding flag: " + bindingFlag);
        }
        List<WireExtension> extensions = WireExtensions.getBlock(buf, java.util.Set.of());
        WireExtensions.ensureExhausted(buf);
        String senderHandle = extractSanitizedHandle(extensions);
        String senderDisplayName = extractSanitizedDisplayName(extensions);
        return new ChatMessagePayload(
                messageId, senderAddress, hlcTimestamp, conversationId, contentType,
                content, replyToMessageId, bindingSig, senderDisplayName, senderHandle);
    }

    private static List<WireExtension> buildProfileExtensions(List<WireExtension> base, ChatMessagePayload chat) {
        boolean hasHandleExt = false;
        boolean hasDisplayNameExt = false;
        if (base != null) {
            for (WireExtension ext : base) {
                if (ext.type() == EXTENSION_SENDER_HANDLE) {
                    hasHandleExt = true;
                } else if (ext.type() == EXTENSION_SENDER_DISPLAY_NAME) {
                    hasDisplayNameExt = true;
                }
            }
        }
        String sanitizedHandle = sanitizeHandle(chat.senderHandle());
        String sanitizedDisplayName = sanitizeDisplayName(chat.senderDisplayName());
        boolean addHandle = !hasHandleExt && sanitizedHandle != null;
        boolean addDisplayName = !hasDisplayNameExt && sanitizedDisplayName != null;
        if (!addHandle && !addDisplayName) {
            return base == null ? List.of() : base;
        }
        List<WireExtension> combined = base == null ? new ArrayList<>(2) : new ArrayList<>(base);
        if (addHandle) {
            combined.add(new WireExtension(EXTENSION_SENDER_HANDLE, utf8(sanitizedHandle)));
        }
        if (addDisplayName) {
            combined.add(new WireExtension(EXTENSION_SENDER_DISPLAY_NAME, utf8(sanitizedDisplayName)));
        }
        return combined;
    }

    private static String extractSanitizedHandle(List<WireExtension> extensions) {
        for (WireExtension ext : extensions) {
            if (ext.type() == EXTENSION_SENDER_HANDLE) {
                return sanitizeHandle(new String(ext.data(), StandardCharsets.UTF_8));
            }
        }
        return null;
    }

    private static String extractSanitizedDisplayName(List<WireExtension> extensions) {
        for (WireExtension ext : extensions) {
            if (ext.type() == EXTENSION_SENDER_DISPLAY_NAME) {
                return sanitizeDisplayName(new String(ext.data(), StandardCharsets.UTF_8));
            }
        }
        return null;
    }

    private static String sanitizeHandle(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("@")) {
            trimmed = trimmed.substring(1);
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return HANDLE_PATTERN.matcher(lower).matches() ? lower : null;
    }

    private static String sanitizeDisplayName(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_DISPLAY_NAME_CODE_POINTS) {
            return null;
        }
        boolean hasForbidden = trimmed.codePoints().anyMatch(cp -> {
            int type = Character.getType(cp);
            return type == Character.CONTROL
                    || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR;
        });
        return hasForbidden ? null : trimmed;
    }

    private static byte[] encodeDeliveryReceipt(DeliveryReceiptPayload delivery, java.util.List<WireExtension> extensions) {
        byte[] conversationIdBytes = utf8(delivery.conversationId());
        byte[] messageIdBytes = utf8(delivery.messageId());

        int size = 1 + 1 + 4 + conversationIdBytes.length + 4 + messageIdBytes.length
                + WireExtensions.encodedSize(extensions);
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.put(DELIVERY_RECEIPT_MARKER);
        buf.put(PROTOCOL_VERSION);
        putBytes(buf, conversationIdBytes);
        putBytes(buf, messageIdBytes);
        WireExtensions.putBlock(buf, extensions);
        return buf.array();
    }

    private static DeliveryReceiptPayload decodeDeliveryReceipt(ByteBuffer buf) {
        String conversationId = getString(buf);
        String messageId = getString(buf);
        WireExtensions.getBlock(buf, java.util.Set.of());
        WireExtensions.ensureExhausted(buf);
        return new DeliveryReceiptPayload(conversationId, messageId);
    }

    private static byte[] encodeReadReceipt(ReadReceiptPayload read, java.util.List<WireExtension> extensions) {
        byte[] conversationIdBytes = utf8(read.conversationId());
        byte[] hlcBytes = utf8(read.readUpToHlcTimestamp().toString());

        int size = 1 + 1 + 4 + conversationIdBytes.length + 4 + hlcBytes.length
                + WireExtensions.encodedSize(extensions);
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.put(READ_RECEIPT_MARKER);
        buf.put(PROTOCOL_VERSION);
        putBytes(buf, conversationIdBytes);
        putBytes(buf, hlcBytes);
        WireExtensions.putBlock(buf, extensions);
        return buf.array();
    }

    private static ReadReceiptPayload decodeReadReceipt(ByteBuffer buf) {
        String conversationId = getString(buf);
        HlcTimestamp readUpToHlcTimestamp = HlcTimestamp.parse(getString(buf));
        WireExtensions.getBlock(buf, java.util.Set.of());
        WireExtensions.ensureExhausted(buf);
        return new ReadReceiptPayload(conversationId, readUpToHlcTimestamp);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void putBytes(ByteBuffer buf, byte[] bytes) {
        buf.putInt(bytes.length);
        buf.put(bytes);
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

    private static String getString(ByteBuffer buf) {
        return new String(getBytes(buf), StandardCharsets.UTF_8);
    }
}
