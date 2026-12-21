package com.p2pchat.daemon.session;

import com.p2pchat.messaging.wire.DeliveryReceiptPayload;
import com.p2pchat.messaging.wire.ReadReceiptPayload;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.BiConsumer;

/**
 * F-4 (pre-m6h-hardening-plan.md): decides whether a delivery or read receipt is believable, and
 * applies it only if so.
 *
 * <p>The rule behind every check here is R-3 (authenticated attribution): anything a peer puts
 * <i>inside</i> a message — a conversation id, a message id — is a <b>claim</b>, not a fact. The
 * only fact is {@code sender}, the peer the transport authenticated. Before this class, {@code
 * SessionManager} passed the payload's own {@code conversationId} straight into storage, and since
 * direct conversation ids are derivable from two public peer ids, any contact could mark your
 * messages to someone else as READ, or DELIVERED.
 *
 * <p>Deliberately free of libsignal and jvm-libp2p so it is tested here with real SQLite (see
 * {@code ReceiptProcessorTest}) — the same testable-seam approach as {@code
 * SessionManager.handleDecryptedPlaintext}. It does no crypto, no network and no event
 * dispatching of its own: state changes are reported through {@code onStateChanged}, which the
 * caller routes to its event executor.
 */
final class ReceiptProcessor {

    private static final Logger log = LoggerFactory.getLogger(ReceiptProcessor.class);

    private final StorageService storage;
    private final PeerId ownPeerId;
    private final BiConsumer<String, DeliveryState> onStateChanged;

    ReceiptProcessor(StorageService storage, PeerId ownPeerId, BiConsumer<String, DeliveryState> onStateChanged) {
        this.storage = storage;
        this.ownPeerId = ownPeerId;
        this.onStateChanged = onStateChanged;
    }

    /**
     * Applies a delivery receipt only if the acknowledged message exists, was sent by this node,
     * and belongs to the conversation with {@code sender}. Anything else is logged and dropped,
     * never an error: a hostile or confused peer must not be able to disturb state it has no
     * claim on, and must not be able to crash the pipeline either.
     */
    void onDeliveryReceipt(PeerId sender, DeliveryReceiptPayload receipt) {
        Message message = storage.getMessage(receipt.messageId());
        if (message == null) {
            drop(sender, "delivery receipt for unknown message " + receipt.messageId());
            return;
        }
        if (!message.senderPeerId().equals(ownPeerId)) {
            drop(sender, "delivery receipt for message " + receipt.messageId() + " that this node did not send");
            return;
        }
        if (!message.conversationId().equals(ConversationIds.direct(ownPeerId, sender))) {
            drop(sender, "delivery receipt for message " + receipt.messageId() + " from a conversation they are not part of");
            return;
        }
        if (storage.updateDeliveryState(receipt.messageId(), DeliveryState.DELIVERED)) {
            onStateChanged.accept(receipt.messageId(), DeliveryState.DELIVERED);
        }
        // else: already DELIVERED or READ (monotonic) -- nothing changed, so nothing to announce.
    }

    /**
     * Applies a read receipt to this node's own messages in the conversation with {@code sender}.
     * The conversation is derived locally from the authenticated sender; the payload's own {@code
     * conversationId} is only compared against it, never used. A mismatch means the peer is
     * naming a conversation it isn't in, so the whole receipt is dropped.
     */
    void onReadReceipt(PeerId sender, ReadReceiptPayload read) {
        String conversationId = ConversationIds.direct(ownPeerId, sender);
        if (!conversationId.equals(read.conversationId())) {
            drop(sender, "read receipt naming conversation " + read.conversationId());
            return;
        }
        List<String> changed = storage.markMessagesReadUpTo(
                conversationId, ownPeerId, read.readUpToHlcTimestamp().toString());
        for (String messageId : changed) {
            onStateChanged.accept(messageId, DeliveryState.READ);
        }
    }

    private static void drop(PeerId sender, String what) {
        log.warn("ignoring {} from {}", what, sender);
    }
}
