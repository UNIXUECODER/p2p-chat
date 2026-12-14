package com.p2pchat.network;

/**
 * Frame types carried over the Relay protocol (see {@link RelayFrame}, {@link RelayFrameCodec}).
 *
 * <ul>
 *   <li>{@link #FORWARD}: client → relay forwarding request ({@code peerId} = target peer ID; optional
 *       client tracking ID may ride in {@link RelayFrame#spoolId()} for {@link #STORED} matching).</li>
 *   <li>{@link #DELIVER}: relay → recipient delivery ({@code peerId} = true original sender; {@code
 *       spoolId > 0} for spooled messages awaiting {@link #ACK}, {@code 0} for live delivery).</li>
 *   <li>{@link #PING} / {@link #PONG}: stream keepalive answered transparently at the protocol layer.</li>
 *   <li>{@link #ACK}: client → relay (F-8c) acknowledging terminal processing of {@code spoolId > 0}.</li>
 *   <li>{@link #STORED}: relay → sender (DR-10) confirming a {@code FORWARD} was delivered live
 *       ({@code spoolId == 0}) or durably spooled ({@code spoolId > 0}).</li>
 * </ul>
 */
public enum RelayFrameType {
    FORWARD,
    DELIVER,
    PING,
    PONG,
    ACK,
    STORED
}
