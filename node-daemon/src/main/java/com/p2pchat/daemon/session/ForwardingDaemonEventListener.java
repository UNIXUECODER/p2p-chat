package com.p2pchat.daemon.session;

import com.p2pchat.model.PeerId;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.TransferState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Breaks a construction-order cycle in the composition root: {@link SessionManager} (and the file
 * transfer handler) need a {@link DaemonEventListener} at construction, but the real listener, the
 * JSON-RPC router, needs the already-built {@code SessionManager}. The same problem {@code
 * PrintingDaemonEventListener.attachSessionManager} solves for the demos.
 *
 * <p>Events that arrive before {@link #setDelegate} is called are dropped, which is correct: no
 * client can be connected yet, so there is nobody to tell. {@link #setNetworkStatusHook} lets the
 * composition root react to connectivity changes (e.g. republish the discovery record when the relay
 * session comes back) without the router knowing about discovery; a hook that throws never
 * prevents the delegate from being notified.
 */
public final class ForwardingDaemonEventListener implements DaemonEventListener {

    private static final Logger log = LoggerFactory.getLogger(ForwardingDaemonEventListener.class);

    private volatile DaemonEventListener delegate = DaemonEventListener.NONE;
    private volatile Runnable networkStatusHook = () -> { };

    public void setDelegate(DaemonEventListener delegate) {
        this.delegate = delegate != null ? delegate : DaemonEventListener.NONE;
    }

    public void setNetworkStatusHook(Runnable hook) {
        this.networkStatusHook = hook != null ? hook : () -> { };
    }

    @Override
    public void onMessageReceived(Message message) {
        delegate.onMessageReceived(message);
    }

    @Override
    public void onDeliveryStateChanged(String messageId, DeliveryState newState) {
        delegate.onDeliveryStateChanged(messageId, newState);
    }

    @Override
    public void onDeliveryStateChanged(String messageId, DeliveryState newState, String failureReason) {
        delegate.onDeliveryStateChanged(messageId, newState, failureReason);
    }

    @Override
    public void onFileOfferReceived(String transferId, PeerId sender, String fileName, long fileSize) {
        delegate.onFileOfferReceived(transferId, sender, fileName, fileSize);
    }

    @Override
    public void onFileTransferProgress(String transferId, int chunksReceived, int totalChunks, TransferState state) {
        delegate.onFileTransferProgress(transferId, chunksReceived, totalChunks, state);
    }

    @Override
    public void onNetworkStatusChanged() {
        try {
            networkStatusHook.run();
        } catch (RuntimeException e) {
            log.warn("network-status hook threw", e);
        }
        delegate.onNetworkStatusChanged();
    }

    @Override
    public void onPeerIdentityChanged(PeerId peer, String direction) {
        delegate.onPeerIdentityChanged(peer, direction);
    }

    @Override
    public void onMessageUnreadable(PeerId peer) {
        delegate.onMessageUnreadable(peer);
    }
}
