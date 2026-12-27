package com.p2pchat.storage.model;

/**
 * An unfinished transfer with what is needed to continue it.
 *
 * @param peerAddress the address the sender gave in its offer, for incoming transfers; may be null
 */
public record ResumableTransfer(FileTransfer transfer, byte[] fileKey, String peerAddress) {
}
