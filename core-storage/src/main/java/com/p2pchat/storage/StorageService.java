package com.p2pchat.storage;

import com.p2pchat.model.PeerId;
import com.p2pchat.storage.model.BlockedPeer;
import com.p2pchat.storage.model.Contact;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.FileTransfer;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.MessageHistoryPage;
import com.p2pchat.storage.model.OutboxEntry;
import com.p2pchat.storage.model.Pagination;
import com.p2pchat.storage.model.PeerRoute;
import com.p2pchat.storage.model.TransferState;

import java.util.List;
import java.util.function.Supplier;

/**
 * The persistence contract sketched in docs/architecture-spec.md §5 — the only core-* module
 * that touches SQLite directly. Backed by {@link SqliteStorageService}; schema defined in
 * docs/architecture-spec.md §9 and applied via {@link MigrationRunner}.
 *
 * <p><b>Scope note (M3d):</b> originally scoped to match spec §5 exactly — five methods,
 * nothing more — deliberately deferring chunk-level and conversation/group methods until a
 * real consumer needed them rather than guessing at a shape in advance.
 *
 * <p><b>M4d update:</b> {@link #markChunkReceived} / {@link #missingChunks} added now that
 * {@code file_chunk_state} has a real consumer (M4c's file transfer).
 *
 * <p><b>M4e update:</b> {@link #saveConversation} added to close the gap M4d flagged and left
 * open — {@code messages.conversation_id REFERENCES conversations}, but nothing could create a
 * {@code conversations} row, so {@link #saveMessage} always failed with a foreign-key violation
 * for any conversation not created by some out-of-band means. See {@link Conversation}'s Javadoc
 * for why this is intentionally narrower than full conversation/membership management, which is
 * still M5/M8's job.
 *
 * <p><b>M5d update:</b> {@link #hasMessage}, {@link #updateDeliveryState}, and
 * {@link #markMessagesReadUpTo} added — the storage-layer half of "message-id dedup + delivery/
 * read receipt state transitions" (see the M5d section of README.md). Deliberately three narrow,
 * targeted methods rather than one general "patch a message" method, matching this interface's
 * existing convention (see {@link #markChunkReceived}) of adding exactly the operation a real
 * caller needs, not a broader one guessed at in advance.
 *
 * <p><b>M6g-1 update:</b> {@link #listConversations}, {@link #listContacts},
 * {@link #getConversation}, and {@link #getContact} added — the read-side gap identified in
 * {@code docs/M6g-gap-analysis-and-plan.md §1.1/§1.3}: every prior milestone only ever needed to
 * write contacts/conversations, never list or look one up by id, so those methods never existed.
 * The JSON-RPC surface (M6g-4) needs all four directly (`contacts.list`, `conversations.list`),
 * and {@code ContactService} (M6g-2) needs {@link #getContact} specifically to make
 * {@code contacts.add} idempotent — see that class's own Javadoc once it exists.
 *
 * <p><b>M6g-2 update:</b> {@link #upsertPeerRoute}, {@link #getPeerRoute}, and
 * {@link #listPeerRoutes} added — the persistence half of the peer routing table
 * ({@code docs/M6g-gap-analysis-and-plan.md §2.3}). {@code PeerRoute} itself lives in {@code
 * core-storage.model} alongside {@link Contact}/{@link Conversation}, not in {@code node-daemon}
 * as that section first sketched — see {@code PeerRoute}'s own Javadoc for why that's a better
 * fit for what turned out to be a plain persisted row, and {@code node-daemon.PeerRoutingTable}
 * for the daemon-level class that actually still lives where the plan put it.
 */
public interface StorageService {

    /** Inserts a message. Callers are responsible for generating a unique {@code messageId}; this is a plain insert, not an upsert. */
    void saveMessage(Message message);

    /** Returns messages in a conversation, oldest first, after {@code page}'s cursor (or from the start, if null/blank), up to {@code page}'s limit. */
    List<Message> queryMessages(String conversationId, Pagination page);

    /**
     * F-11c: returns the newest {@code limit} messages (or up to {@code limit} messages strictly older
     * than {@code beforeHlcTimestamp} when provided), ordered ascending for display, plus
     * {@code nextBefore} when older messages remain.
     */
    MessageHistoryPage queryMessagesBefore(String conversationId, String beforeHlcTimestamp, int limit);

    /** Inserts a contact. */
    void saveContact(Contact contact);

    /**
     * Inserts file-transfer metadata. Unlike {@link #saveMessage}/{@link #saveContact}, this IS
     * safe to call more than once for the same {@code transferId} (existing rows are left
     * untouched, not overwritten) — {@code file_chunk_state} has a foreign key on this table
     * (see V001__init.sql), so a resumed transfer legitimately re-establishes this row before
     * {@link #markChunkReceived} can be called.
     */
    void saveFileMetadata(FileTransfer transfer);

    /**
     * M6g-3: transitions a transfer's {@code state} (OFFERED → ACCEPTED → IN_PROGRESS →
     * COMPLETED/FAILED, per {@code TransferState}). A genuinely separate method from {@link
     * #saveFileMetadata} on purpose, not an oversight of that method's own contract — {@code
     * saveFileMetadata} is deliberately {@code INSERT OR IGNORE} (see its own Javadoc: "existing
     * rows are left untouched"), which makes it structurally incapable of ever changing a stored
     * row's state once the row exists, no matter what {@code TransferState} value the caller
     * passes in on a later call. This method exists for exactly the update that one can't do —
     * same "narrow, targeted method matching a real caller's need" convention as {@link
     * #updateDeliveryState}, which this mirrors field-for-field on the sibling {@code messages}
     * table. A no-op, not an error, if {@code transferId} doesn't exist — matching {@code
     * updateDeliveryState}'s own established behavior for an unknown id.
     */
    void updateTransferState(String transferId, TransferState newState);

    /**
     * Returns the current {@link TransferState} of the specified {@code transferId}, or {@code null}
     * if no file transfer record with this ID exists.
     */
    TransferState getTransferState(String transferId);

    /** Updates the destination {@code local_path} recorded on a {@code file_transfers} row once accepted. */
    default void updateTransferLocalPath(String transferId, String localPath) {
    }

    /** Loads a single persisted {@link FileTransfer} by id, or {@code null} if absent. */
    default FileTransfer getFileTransfer(String transferId) {
        return null;
    }

    /**
     * Lists persisted {@link FileTransfer} rows ordered chronologically ({@code created_at ASC}),
     * filtered to {@code conversationId} when non-null or across all conversations when {@code null}.
     */
    default List<FileTransfer> listFileTransfers(String conversationId) {
        return List.of();
    }

    /**
     * Resets chunk tracking and transfer state for {@code transferId} — deletes all rows from
     * {@code file_chunk_state} for this transfer and resets {@code file_transfers.state} back to
     * {@link TransferState#OFFERED}. Used when retrying a previously {@link TransferState#FAILED}
     * transfer so that fresh chunk requests can be issued from scratch.
     */
    void resetChunkState(String transferId);

    /**
     * Inserts a conversation. Safe to call more than once for the same {@code conversationId}
     * (existing rows are left untouched, not overwritten) — same upsert reasoning as
     * {@link #saveFileMetadata}: a 1:1 conversation with a given contact is naturally
     * re-derived/re-seeded each time a message is sent to them, not created exactly once up
     * front, so callers must be free to call this unconditionally before every
     * {@link #saveMessage} without checking "does this conversation already exist" themselves.
     */
    void saveConversation(Conversation conversation);

    /**
     * Records that a chunk has been received for a transfer. Idempotent — marking an
     * already-received chunk again is a no-op, not an error. Deliberately does not store the
     * chunk's bytes; {@code file_chunk_state} (docs/architecture-spec.md §9) only ever tracked a
     * boolean per chunk. Durably keeping the actual decrypted bytes so a restart has something
     * to resume <i>into</i>, not just something to avoid re-requesting, is the caller's job —
     * see {@code FileReceiverMain}, which writes each chunk directly into the output file at its
     * correct byte offset before calling this.
     */
    void markChunkReceived(String transferId, int chunkIndex);

    /** Returns the indices in {@code [0, totalChunks)} NOT yet marked received for this transfer — empty means the transfer is complete. */
    List<Integer> missingChunks(String transferId, int totalChunks);

    /** Returns how many unique chunks in this transfer are currently marked received. */
    int countReceivedChunks(String transferId);

    /**
     * M5d: returns true if a message with this {@code messageId} has already been persisted.
     * Callers receiving an inbound {@code ChatMessagePayload} check this <i>before</i> calling
     * {@link #saveMessage} — docs/architecture-spec.md §15's "Duplicate message delivery (e.g.
     * via both a direct reconnect and a queued relay copy) → dedup on message_id at the storage
     * layer before it ever reaches the UI."
     *
     * <p>Deliberately a query the caller consults, not a behavior change to {@link #saveMessage}
     * itself. {@link #saveMessage} stays a plain insert (see its own Javadoc) so a genuine bug
     * that tries to reuse a {@code messageId} for two different messages fails loudly with a
     * primary-key violation, instead of an {@code INSERT OR IGNORE} silently discarding the
     * second one and masking the bug — the same "fail loud on a real bug, upsert only for a
     * legitimately-repeatable call" distinction {@link #saveFileMetadata} vs. this interface's
     * plain-insert methods already draws.
     */
    boolean hasMessage(String messageId);

    /**
     * M5d: updates the {@code delivery_state} of one existing message, identified by
     * {@code messageId}. Two real callers: an inbound {@code DeliveryReceiptPayload}
     * (state → {@code DELIVERED}, for a message this node originally sent), and a local
     * "mark read" action on a message this device received (state → {@code READ}).
     *
     * <p><b>F-4: monotonic.</b> The state only ever moves to a strictly higher {@link
     * DeliveryState#rank()}; a lower or equal one is ignored, enforced in SQL. So a late
     * {@code SENT} (the send-completion callback races the receipt handler on another thread)
     * can never overwrite {@code DELIVERED}, and a late {@code DELIVERED} can never overwrite
     * {@code READ}. A retry that must legitimately start over needs its own explicit reset path
     * (F-8b), not this method.
     *
     * <p>A no-op (does not throw) if {@code messageId} doesn't exist — a receipt racing ahead of,
     * or arriving after, a local dedup/cleanup path shouldn't be able to crash the caller.
     *
     * @return {@code true} only if a row actually changed — callers use this to decide whether
     *         there is a state change worth announcing, so a UI is never told "DELIVERED" about a
     *         message that is already {@code READ}.
     */
    boolean updateDeliveryState(String messageId, DeliveryState newState);

    /**
     * The one permitted step down in rank: {@code SENT} to {@code FAILED}, for a message whose
     * delivery was never confirmed within the outbox lifetime. A later receipt still advances it.
     *
     * @return {@code true} only if the message was {@code SENT} and is now {@code FAILED}
     */
    boolean expireUnconfirmed(String messageId);

    /**
     * F-7d: cancels every transfer still in {@code OFFERED} whose {@code created_at} is before
     * {@code createdBeforeEpochMs}, and returns how many it changed. {@code ACCEPTED},
     * {@code IN_PROGRESS}, {@code PAUSED} and finished transfers are never touched -- those are the
     * resumable ones. Used at startup: an offer is held in memory until the user accepts it, so one
     * left {@code OFFERED} in the database by a previous run can no longer be accepted (the sender
     * must re-offer) and would otherwise stay "pending" forever.
     */
    int cancelStaleOfferedTransfers(long createdBeforeEpochMs);

    /**
     * Saves (or with a null key, removes) what is needed to resume a transfer. Ignored for a
     * completed or cancelled transfer.
     */
    void saveTransferKey(String transferId, byte[] fileKey, String peerAddress);

    /**
     * Makes every unconfirmed message to {@code peerId} due again, including ones the relay held
     * and ones out of resends, because the peer has asked for them. Untrusted-identity rows stay parked.
     */
    int wakeOutboxForResend(PeerId peerId, long dueAtMillis);

    /**
     * Makes relay-held messages to {@code peerId} queued before {@code createdBefore} due again,
     * unless they have used up their resends.
     */
    int recheckRelayHeldBefore(PeerId peerId, long createdBefore, long dueAtMillis);

    /** Transfers that still hold a key and are neither completed nor cancelled. */
    List<com.p2pchat.storage.model.ResumableTransfer> resumableTransfers();

    /**
     * F-4: a single message by id, or {@code null} if none exists — never throws for a missing id.
     * Exists so a receipt handler can check that a message really is one this node sent, in the
     * conversation the receipt's authenticated sender belongs to, before acting on the receipt.
     */
    Message getMessage(String messageId);

    /**
     * M5d: marks every message in {@code conversationId} <b>authored by {@code senderPeerId}</b>
     * with {@code hlc_timestamp <= readUpToHlcTimestamp} as {@code READ}. The handler for an
     * inbound {@code ReadReceiptPayload}: the receipt's sender is reporting they've read
     * everything up to a point in the conversation, so this updates the delivery_state of
     * <i>this node's own outgoing messages</i> in that range — never the receipt-sender's own
     * messages, which this node has no authority to mark on their behalf. {@code senderPeerId}
     * is therefore always this node's own {@code PeerId} at the call site, not the receipt's
     * remote sender.
     *
     * <p>{@code hlc_timestamp} comparison is plain SQLite {@code TEXT} ordering
     * ({@code <=} on the column), which is safe here specifically because
     * {@code core-messaging.HlcTimestamp#toString()}'s fixed-width zero-padded encoding makes
     * string order agree with causal order exactly (see that class's own Javadoc and
     * {@code HlcTimestampTest.stringOrderingMatchesCompareTo}) — not a coincidence this method
     * relies on without justification.
     *
     * @return the ids of the messages whose state this call actually changed to {@code READ}
     *         (those already {@code READ} are not repeated), so the caller can announce exactly
     *         those changes. Empty if nothing changed. Select and update share one transaction.
     */
    List<String> markMessagesReadUpTo(String conversationId, PeerId senderPeerId, String readUpToHlcTimestamp);

    /**
     * M6g-1: every conversation, most-recently-active first. "Active" means the {@code
     * hlc_timestamp} of the conversation's most recent message if it has any messages yet, or
     * {@code created_at} otherwise — a freshly-seeded conversation with no messages (see
     * {@link #saveConversation}'s upsert note on why that's a real, common state) still needs a
     * deterministic, sensible position in the list rather than sorting arbitrarily or being
     * excluded. Two conversations with no messages sort by {@code created_at} relative to each
     * other; a conversation with messages always sorts ahead of one without, regardless of when
     * either was created, since "most recently active" is about activity, not age.
     */
    List<Conversation> listConversations();

    /** M6g-1: every contact, alphabetical by display name (case-insensitive), then by {@code peerId} to break ties deterministically. */
    List<Contact> listContacts();

    /** Marks whether the user added or accepted this contact. New rows are accepted by default. */
    void setContactAccepted(PeerId peerId, boolean accepted);

    /** False for an unknown peer. */
    boolean isContactAccepted(PeerId peerId);

    /** M6g-1: a single conversation by id, or {@code null} if none exists — never throws for a missing id. */
    Conversation getConversation(String conversationId);

    /** M6g-1: a single contact by peer id, or {@code null} if none exists — never throws for a missing id. */
    Contact getContact(PeerId peerId);

    /**
     * Updates the safety-number verification flag on an existing contact.
     *
     * @return {@code true} if a contact row existed for {@code peerId}, {@code false} otherwise.
     */
    default boolean setContactVerified(PeerId peerId, boolean verified) {
        throw new UnsupportedOperationException("setContactVerified not implemented");
    }

    /**
     * Updates an existing contact's display name when non-blank, preserving {@code verified} and {@code added_at}.
     */
    default void updateContactDisplayName(PeerId peerId, String displayName) {
        // optional default no-op for lightweight test doubles
    }

    /** Updates an existing contact's verified {@code @handle} (stored without leading {@code '@'}). */
    default void updateContactHandle(PeerId peerId, String handle) {
        // optional default no-op for lightweight test doubles
    }

    /** Adds or updates a peer on the persistent blocklist. */
    default void blockPeer(PeerId peerId, String reason, long blockedAt) {
        throw new UnsupportedOperationException("blockPeer not implemented");
    }

    /** Removes a peer from the persistent blocklist; returns {@code true} if the peer was blocked. */
    default boolean unblockPeer(PeerId peerId) {
        return false;
    }

    /** Returns {@code true} if {@code peerId} is currently on the persistent blocklist. */
    default boolean isPeerBlocked(PeerId peerId) {
        return false;
    }

    /** Lists all currently blocked peers ordered by {@code blocked_at DESC}. */
    default List<BlockedPeer> listBlockedPeers() {
        return List.of();
    }

    /**
     * Clears cached pre-key bundle bytes and discovery sequence watermark for {@code peerId} so a
     * fresh discovery lookup after a remote device reinstall/session reset can accept sequence 1.
     */
    default void clearPeerPreKeyBundle(PeerId peerId) {
    }

    /**
     * Reschedules all pending/failed outbox entries for {@code targetPeerId} (including previously
     * held {@code UNTRUSTED_IDENTITY} entries) after an explicit user-authorized session reset.
     */
    default int rescheduleAllOutboxForPeer(PeerId targetPeerId, long dueAtMillis) {
        return 0;
    }

    /**
     * M6g-2: records (or refreshes) what this daemon currently knows about reaching {@code
     * observed.peerId()}. Merge semantics, not a blind overwrite: any field left {@code null} on
     * {@code observed} preserves whatever this daemon already had stored for that field, rather
     * than erasing it. Necessary because the real call sites — a discovery lookup, an inbound
     * message's {@code senderAddress}, {@code contacts.add}, a relay registration — each learn a
     * different subset of a peer's route at different times; a blind overwrite from any one of
     * them would silently discard whatever the others had already contributed. {@code lastSeen}
     * is the one exception — always taken from {@code observed}, never preserved, since every
     * call to this method represents a real, fresh observation worth recording as such.
     *
     * <p>The first call for a given {@code peerId} has nothing to merge against, so it behaves
     * as a plain insert of exactly what {@code observed} contains, {@code null}s included.
     *
     * @return the row as it exists after the merge — saves a caller a follow-up {@link
     *         #getPeerRoute} just to see the result.
     */
    PeerRoute upsertPeerRoute(PeerRoute observed);

    /** M6g-2: a single peer route by peer id, or {@code null} if this daemon has never observed one. */
    PeerRoute getPeerRoute(PeerId peerId);

    /** M6g-2: every known peer route, most-recently-observed first. */
    List<PeerRoute> listPeerRoutes();

    /** F-9 (DR-8): reads a persisted string entry from {@code daemon_state}, or {@code null} if absent. */
    String getDaemonState(String key);

    /** F-9 (DR-8): stores a string entry in {@code daemon_state}. */
    void setDaemonState(String key, String value);

    /**
     * F-9 (DR-8): atomically increments and persists a monotonic sequence counter stored under {@code key}
     * in {@code daemon_state}. Starts at {@code 1} when {@code key} is absent.
     */
    long nextDaemonSequence(String key);

    /** F-8b: inserts or replaces an outbox retry record for an outbound message. */
    void saveOutboxEntry(OutboxEntry entry);

    /** F-8b: loads the outbox entry for {@code messageId}, or {@code null} if absent. */
    OutboxEntry getOutboxEntry(String messageId);

    /** F-8b: lists due outbox entries whose {@code next_attempt_at <= nowMillis}, ordered oldest first. */
    List<OutboxEntry> listDueOutboxEntries(long nowMillis, int limit);

    /** F-8b: updates attempt count, next scheduled retry timestamp, last error, and {@code SENT} resend count. */
    void updateOutboxAttempt(String messageId, int attempts, long nextAttemptAt, String lastError, int sentResends);

    /** F-8b / DR-10: marks the outbox entry as confirmed stored/forwarded by the relay ({@code STORED} ack). */
    void markOutboxRelayStored(String messageId);

    /** F-8b: removes an outbox entry once delivered, expired, or permanently settled. */
    void deleteOutboxEntry(String messageId);

    /** F-8b: resets due timestamp for unconfirmed {@code SENDING} rows at startup recovery so crashed sends retry immediately. */
    int rescheduleStuckSendingOnStartup(long dueAtMillis);

    /**
     * F-8b: accelerates retryable failed/sending outbox entries (excluding {@code Long.MAX_VALUE}
     * non-retryable holds like {@code UNTRUSTED_IDENTITY} and excluding already-{@code SENT} rows)
     * so offline-queued messages flush immediately when transport/relay reconnects.
     */
    int rescheduleRetryableFailures(long dueAtMillis);

    /**
     * Runs {@code work} inside a single SQLite transaction, committing on normal return and rolling
     * back if {@code work} throws. The database lock is held for the whole transaction, so other
     * threads' reads and writes wait for it rather than landing inside it. Re-entrant: a nested call
     * joins the enclosing transaction (no early commit); if a nested body throws, the outermost
     * call rolls everything back even when the outer body swallows the exception, and throws
     * {@link IllegalStateException}. The body must call storage only — never crypto, the network,
     * or an event listener (hardening plan R-1).
     */
    <T> T runInTransaction(Supplier<T> work);
}
