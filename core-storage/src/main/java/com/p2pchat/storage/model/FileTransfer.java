package com.p2pchat.storage.model;

import com.p2pchat.model.PeerId;

/**
 * Mirrors the {@code file_transfers} table (V001 + V008 {@code direction}, {@code peer_id}).
 */
public record FileTransfer(
        String transferId,
        String conversationId,
        String fileName,
        long fileSize,
        String fileHash,
        int chunkSize,
        int totalChunks,
        TransferState state,
        String localPath,
        long createdAt,
        String direction,
        PeerId peerId
) {

    public FileTransfer(
            String transferId,
            String conversationId,
            String fileName,
            long fileSize,
            String fileHash,
            int chunkSize,
            int totalChunks,
            TransferState state,
            String localPath,
            long createdAt) {
        this(transferId, conversationId, fileName, fileSize, fileHash,
                chunkSize, totalChunks, state, localPath, createdAt, "INCOMING", null);
    }

    public FileTransfer {
        if (direction == null || direction.isBlank()) {
            direction = "INCOMING";
        }
    }
}
