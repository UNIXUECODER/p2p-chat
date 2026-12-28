package com.p2pchat.daemon.rpc;

import com.p2pchat.daemon.json.JsonArray;
import com.p2pchat.daemon.json.JsonNull;
import com.p2pchat.daemon.json.JsonNumber;
import com.p2pchat.daemon.json.JsonObject;
import com.p2pchat.daemon.json.JsonString;
import com.p2pchat.daemon.json.JsonValue;
import com.p2pchat.identity.Identity;
import com.p2pchat.model.PeerId;
import com.p2pchat.storage.model.BlockedPeer;
import com.p2pchat.storage.model.Contact;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.FileTransfer;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.PeerRoute;
import com.p2pchat.storage.model.TransferState;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * M6g-4: maps this project's domain records onto the JSON shapes {@code
 * docs/architecture-spec.md §4}/{@code §7} describe, kept separate from {@link JsonRpcRouter}'s
 * own dispatch logic — the same separation-of-concerns split this project already draws between
 * orchestration classes ({@code ContactService}) and codecs ({@code DiscoveryRecordCodec}), even
 * though this class's own job (Java record → {@code JsonValue} tree) is narrower than a full
 * codec's (no parsing direction — nothing in this milestone's scope ever needs to turn a client-
 * supplied JSON object back into one of these domain records; every RPC method that accepts one
 * of these shapes as input reads individual fields directly via {@link JsonRpcRequest}'s own
 * accessors instead).
 *
 * <p><b>Field names follow {@code §4}'s domain-model sketch, except where {@code §7}'s own wire
 * examples explicitly diverge</b> — namely {@link #messageJson}, where {@code §7}'s push-event
 * example uses {@code content} for a message's decrypted body, not {@code §4}'s {@code
 * plaintext}. Since {@code §7} is the actual wire contract a frontend builds against (per {@code
 * docs/M6g-gap-analysis-and-plan.md §2.2}: "§7 is the spec... where they disagree, the spec
 * wins"), this follows {@code content} — the Java field is still {@code Message.plaintext()},
 * only the JSON key differs, and only here, not internally.
 */
final class RpcJsonMapper {

    private RpcJsonMapper() {
    }

    /**
     * @param canonicalPeerId the libp2p peer id ({@code SessionManager.localPeerId()}) — used
     *                        for the {@code peerId} field in place of {@code appIdentity.peerId()}
     *                        (the app-identity's own internal hex id), per {@code
     *                        docs/M6g-gap-analysis-and-plan.md §1.1}'s explicit resolution for
     *                        {@code identity.get}: "Must return the libp2p peer ID (canonical
     *                        runtime identity), not just the app-identity hex ID." Applied to
     *                        {@code identity.create}'s response too, for the same reason and for
     *                        consistency between the two methods' response shapes.
     */
    static JsonObject identityJson(Identity appIdentity, PeerId canonicalPeerId) {
        return identityJson(appIdentity, canonicalPeerId, null);
    }

    static JsonObject identityJson(Identity appIdentity, PeerId canonicalPeerId, String handle) {
        return JsonObject.builder()
                .put("peerId", canonicalPeerId.value())
                .put("displayName", appIdentity.displayName())
                .put("handle", handle == null ? JsonNull.INSTANCE : new JsonString(handle))
                .put("identityPublicKey", Base64.getEncoder().encodeToString(appIdentity.publicKey()))
                .put("createdAt", appIdentity.createdAt())
                .build();
    }

    static JsonObject contactJson(Contact contact) {
        return contactJson(contact, null, List.of());
    }

    static JsonObject contactJson(Contact contact, List<String> warnings) {
        return contactJson(contact, null, warnings);
    }

    static JsonObject contactJson(Contact contact, String conversationId, List<String> warnings) {
        String formattedHandle = (contact.handle() == null || contact.handle().isBlank())
                ? null
                : (contact.handle().startsWith("@") ? contact.handle() : "@" + contact.handle());
        JsonObject.Builder builder = JsonObject.builder()
                .put("peerId", contact.peerId().value())
                .put("displayName", contact.displayName())
                .put("handle", formattedHandle == null ? JsonNull.INSTANCE : new JsonString(formattedHandle))
                .put("verified", contact.verified())
                .put("addedAt", contact.addedAt());
        if (conversationId != null) {
            builder.put("conversationId", conversationId);
        }
        if (warnings != null && !warnings.isEmpty()) {
            JsonArray.Builder array = JsonArray.builder();
            for (String warning : warnings) {
                array.add(new JsonString(warning));
            }
            builder.put("warnings", array.build());
        }
        return builder.build();
    }

    static JsonArray contactsJson(List<Contact> contacts, Predicate<PeerId> accepted) {
        JsonArray.Builder builder = JsonArray.builder();
        for (Contact contact : contacts) {
            JsonObject.Builder item = JsonObject.builder();
            contactJson(contact).members().forEach(item::put);
            builder.add(item.put("accepted", accepted.test(contact.peerId())).build());
        }
        return builder.build();
    }

    static JsonObject conversationJson(Conversation conversation) {
        // "members" from §4's original domain-model sketch is deliberately omitted -- it does
        // not exist on core-storage.model.Conversation (see that record's own Javadoc for why:
        // real membership tracking is M5/M8 design work, not guessed at here), so there is
        // nothing to serialize even if this method wanted to include it.
        return JsonObject.builder()
                .put("conversationId", conversation.conversationId())
                .put("type", conversation.type().name())
                .put("name", conversation.name())
                .put("createdAt", conversation.createdAt())
                .build();
    }

    static JsonArray conversationsJson(List<Conversation> conversations) {
        JsonArray.Builder builder = JsonArray.builder();
        for (Conversation conversation : conversations) {
            builder.add(conversationJson(conversation));
        }
        return builder.build();
    }

    /** See class Javadoc for why the JSON key is {@code content}, not {@code plaintext}. */
    static JsonObject messageJson(Message message) {
        return messageBuilder(message).build();
    }

    private static JsonObject messageJson(Message message, String failureReason) {
        return messageBuilder(message).put("failureReason", failureReason).build();
    }

    private static JsonObject.Builder messageBuilder(Message message) {
        return JsonObject.builder()
                .put("messageId", message.messageId())
                .put("conversationId", message.conversationId())
                .put("senderPeerId", message.senderPeerId().value())
                .put("senderDeviceId", message.senderDeviceId().value())
                .put("hlcTimestamp", message.hlcTimestamp())
                .put("contentType", message.contentType())
                .put("content", new String(message.plaintext(), StandardCharsets.UTF_8))
                .put("state", message.state().name())
                .put("replyToMessageId", message.replyToMessageId() == null
                        ? JsonNull.INSTANCE : new JsonString(message.replyToMessageId()))
                .put("createdAt", message.createdAt());
    }

    static JsonObject blockedPeerJson(BlockedPeer blocked) {
        return JsonObject.builder()
                .put("peerId", blocked.peerId().value())
                .put("reason", blocked.reason() == null ? JsonNull.INSTANCE : new JsonString(blocked.reason()))
                .put("blockedAt", blocked.blockedAt())
                .build();
    }

    static JsonArray blockedPeersJson(List<BlockedPeer> blockedPeers) {
        JsonArray.Builder builder = JsonArray.builder();
        for (BlockedPeer bp : blockedPeers) {
            builder.add(blockedPeerJson(bp));
        }
        return builder.build();
    }

    static JsonObject fileTransferJson(FileTransfer transfer, int chunksReceived) {
        int effectiveChunks = transfer.state() == TransferState.COMPLETED
                ? transfer.totalChunks()
                : Math.min(transfer.totalChunks(), Math.max(0, chunksReceived));
        return JsonObject.builder()
                .put("transferId", transfer.transferId())
                .put("conversationId", transfer.conversationId())
                .put("fileName", transfer.fileName())
                .put("fileSize", transfer.fileSize())
                .put("fileHash", transfer.fileHash())
                .put("chunkSize", transfer.chunkSize())
                .put("totalChunks", transfer.totalChunks())
                .put("chunksReceived", effectiveChunks)
                .put("state", transfer.state().name())
                .put("direction", transfer.direction())
                .put("peerId", transfer.peerId() == null
                        ? JsonNull.INSTANCE : new JsonString(transfer.peerId().value()))
                .put("localPath", transfer.localPath() == null
                        ? JsonNull.INSTANCE : new JsonString(transfer.localPath()))
                .put("createdAt", transfer.createdAt())
                .build();
    }

    /** F-11c: paginated history envelope containing ascending messages and optional {@code nextBefore}. */
    static JsonObject messagesHistoryJson(List<Message> messages, String nextBefore,
                                          Function<Message, String> failureReason) {
        JsonArray.Builder items = JsonArray.builder();
        for (Message message : messages) {
            String reason = failureReason.apply(message);
            items.add(reason == null ? messageJson(message) : messageJson(message, reason));
        }
        return JsonObject.builder()
                .put("messages", items.build())
                .put("nextBefore", nextBefore == null ? JsonNull.INSTANCE : new JsonString(nextBefore))
                .build();
    }

    /** The {@code network.status} shape — field-for-field against {@code docs/M6g-gap-analysis-and-plan.md §2.4}. */
    static JsonObject networkStatusJson(PeerId peerId, String displayName, String[] listenAddresses,
                                         boolean relayConnected, int connectedPeerCount) {
        String fallbackState = relayConnected ? "CONNECTED" : "NONE_CONFIGURED";
        return networkStatusJson(peerId, displayName, listenAddresses, relayConnected, connectedPeerCount,
                fallbackState, null, null);
    }

    static JsonObject uninitializedNetworkStatusJson() {
        return JsonObject.builder()
                .put("state", DaemonLifecycleState.UNINITIALIZED.name())
                .put("peerId", JsonNull.INSTANCE)
                .put("displayName", JsonNull.INSTANCE)
                .put("listenAddresses", JsonArray.builder().build())
                .put("relayConnected", false)
                .put("connectedPeerCount", 0)
                .put("relayState", DaemonLifecycleState.UNINITIALIZED.name())
                .put("activeRelay", JsonNull.INSTANCE)
                .put("lastDiscoveryPublishAt", JsonNull.INSTANCE)
                .build();
    }

    static JsonObject lockedNetworkStatusJson(PeerId peerId, String displayName) {
        return JsonObject.builder()
                .put("state", DaemonLifecycleState.LOCKED.name())
                .put("peerId", peerId == null ? JsonNull.INSTANCE : new JsonString(peerId.value()))
                .put("displayName", displayName == null ? JsonNull.INSTANCE : new JsonString(displayName))
                .put("listenAddresses", JsonArray.builder().build())
                .put("relayConnected", false)
                .put("connectedPeerCount", 0)
                .put("relayState", DaemonLifecycleState.LOCKED.name())
                .put("activeRelay", JsonNull.INSTANCE)
                .put("lastDiscoveryPublishAt", JsonNull.INSTANCE)
                .build();
    }

    /** Full A-4f + F-11a {@code network.status} shape adding state, relay state, active relay, and publish time. */
    static JsonObject networkStatusJson(PeerId peerId, String displayName, String[] listenAddresses,
                                         boolean relayConnected, int connectedPeerCount,
                                         String relayState, String activeRelay, Long lastDiscoveryPublishAt) {
        JsonArray.Builder addresses = JsonArray.builder();
        for (String address : listenAddresses) {
            addresses.add(new JsonString(address));
        }
        return JsonObject.builder()
                .put("state", DaemonLifecycleState.READY.name())
                .put("peerId", peerId.value())
                .put("displayName", displayName)
                .put("listenAddresses", addresses.build())
                .put("relayConnected", relayConnected)
                .put("connectedPeerCount", connectedPeerCount)
                .put("relayState", relayState)
                .put("activeRelay", activeRelay)
                .put("lastDiscoveryPublishAt", lastDiscoveryPublishAt == null
                        ? JsonNull.INSTANCE : JsonNumber.of(lastDiscoveryPublishAt))
                .build();
    }

    static JsonObject connectedPeerJson(PeerId peerId, String displayName, long lastSeen, boolean hasSession) {
        return connectedPeerJson(peerId, displayName, lastSeen, hasSession,
                hasSession ? "UNKNOWN" : "UNREACHABLE", false);
    }

    static JsonObject connectedPeerJson(PeerId peerId, String displayName, long lastSeen,
                                        boolean hasSession, String pathStatus, boolean connected) {
        return JsonObject.builder()
                .put("peerId", peerId.value())
                .put("displayName", displayName)
                .put("lastSeen", lastSeen)
                .put("hasSession", hasSession)
                .put("pathStatus", pathStatus)
                .put("connected", connected)
                .build();
    }

    static JsonValue emptyResult() {
        return JsonObject.of();
    }
}
