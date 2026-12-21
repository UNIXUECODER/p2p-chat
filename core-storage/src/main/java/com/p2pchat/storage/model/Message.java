package com.p2pchat.storage.model;

import com.p2pchat.model.DeviceId;
import com.p2pchat.model.PeerId;

/**
 * Mirrors the {@code messages} table (V001 + V008 {@code reply_to_message_id}).
 */
public record Message(
        String messageId,
        String conversationId,
        PeerId senderPeerId,
        DeviceId senderDeviceId,
        String hlcTimestamp,
        String contentType,
        byte[] plaintext,
        DeliveryState state,
        long createdAt,
        String replyToMessageId
) {

    public Message(
            String messageId,
            String conversationId,
            PeerId senderPeerId,
            DeviceId senderDeviceId,
            String hlcTimestamp,
            String contentType,
            byte[] plaintext,
            DeliveryState state,
            long createdAt) {
        this(messageId, conversationId, senderPeerId, senderDeviceId, hlcTimestamp,
                contentType, plaintext, state, createdAt, null);
    }
}
