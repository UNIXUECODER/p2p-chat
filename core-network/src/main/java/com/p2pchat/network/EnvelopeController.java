package com.p2pchat.network;

/**
 * Returned once an Envelope stream is active. Lets either side send raw bytes to the other and
 * release the underlying libp2p stream once finished (F-3b).
 */
public interface EnvelopeController {
    void send(byte[] data);

    /** Closes the underlying stream. Safe to call repeatedly or after the remote already closed. */
    void close();
}
