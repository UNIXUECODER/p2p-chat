package com.p2pchat.daemon.session;

import com.p2pchat.filetransfer.ChunkCipher;
import com.p2pchat.filetransfer.EncryptedChunk;
import com.p2pchat.filetransfer.FileChunker;
import com.p2pchat.filetransfer.FileKey;
import com.p2pchat.filetransfer.wire.FileChunkPayload;
import com.p2pchat.filetransfer.wire.FileChunkRequestPayload;
import com.p2pchat.filetransfer.wire.FileOfferPayload;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.FileTransfer;
import com.p2pchat.storage.model.PeerRoute;
import com.p2pchat.storage.model.ResumableTransfer;
import com.p2pchat.storage.model.TransferState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * M6g-3: consolidates {@code FileSenderMain}/{@code FileReceiverMain}'s (M4c/M4d) proven chunk
 * logic — offer/request/chunk negotiation, AES-256-GCM per-chunk encryption, storage-backed
 * resume via {@code missingChunks}/{@code markChunkReceived} — into a real {@link
 * FileTransferHandler} implementation {@link SessionManager} can hold for the life of the daemon,
 * serving any number of concurrent transfers with any number of peers, rather than the one-shot,
 * single-transfer shape those demo Mains needed.
 *
 * <p>This is a port, not a transcription — a few real, deliberate behavioral differences from the
 * demos' proven logic, each because the daemon context genuinely calls for it:
 *
 * <ul>
 *   <li><b>A real accept gate.</b> {@code FileReceiverMain} requested chunks immediately on
 *   receiving any offer — reasonable for a demo proving the wire mechanics work, but this
 *   project's own spec (§7) has a separate {@code files.accept} RPC method, and the schema's
 *   own {@code TransferState} enum already distinguishes {@code OFFERED} from {@code ACCEPTED}
 *   from {@code IN_PROGRESS} — distinctions the demo's logic never actually used. {@link
 *   #onFileOffer} now stops at {@code OFFERED} and fires {@link
 *   DaemonEventListener#onFileOfferReceived}; chunks aren't requested until {@link
 *   #acceptFileTransfer} is actually called.</li>
 *   <li><b>Conversation IDs match chat's.</b> The demo used an ad-hoc {@code "direct-" +
 *   senderPeerId} placeholder — from before {@code ConversationIds.direct} (the canonical,
 *   sorted-pair scheme chat messages actually use) existed. Reusing it here means a file transfer and a chat message between the same two peers
 *   land in the same conversation, not two different ones.</li>
 *   <li><b>Sends go through {@code OutboundMessageService}, not raw {@code sendEnvelope}.</b> The
 *   demos predate {@code ConnectionStrategy}/{@code OutboundMessageService} (M6b) entirely, so
 *   they never had relay fallback — routing file-transfer replies through the same {@link
 *   FileTransferHandler.EncryptAndSend} seam chat already uses means a chunk request or a chunk
 *   reply now gets the same direct-then-relay fallback a chat message does, for free.</li>
 *   <li><b>No manual {@code CompletableFuture.runAsync} wrapping for the Netty-deadlock fix the
 *   demos needed.</b> Verified, not assumed: {@code OutboundMessageService.send} already runs the
 *   actual blocking work on its own dedicated pool via {@code CompletableFuture.supplyAsync}, and
 *   this handler is only ever called from {@code SessionManager}'s {@code inboundExecutor} — a
 *   plain dedicated thread, never jvm-libp2p's own Netty event-loop thread the demos' fix was
 *   actually protecting against. The underlying reason for that fix doesn't apply here.</li>
 *   <li><b>A hash mismatch is recorded, not just printed.</b> The demo's {@code completeTransfer}
 *   only ever printed "M4d FAILED" to the console. A real daemon transitions the transfer to
 *   {@code TransferState.FAILED} so a future caller querying transfer state sees it.</li>
 *   <li><b>A re-offer for an already-accepted transfer doesn't un-accept it.</b> A genuine, if
 *   narrow, correctness gap a naive port would have reintroduced: if a sender resends an offer
 *   (e.g. its own send timed out and it retried) for a transfer this daemon already accepted and
 *   is actively receiving chunks for, blindly overwriting this handler's in-memory bookkeeping
 *   would discard the chosen save path mid-transfer. {@link #onFileOffer} checks for this and
 *   leaves an already-accepted transfer's state alone.</li>
 * </ul>
 *
 * <p><b>Known limitation, named rather than silently accepted:</b> a transfer sitting at {@code
 * OFFERED} — received, but not yet accepted — does not survive a daemon restart. The offer's
 * negotiation-critical details (the AES file key, the sender's reply address) live only in this
 * handler's in-memory maps, deliberately never persisted in cleartext — the same security posture
 * {@code FileKey} itself already takes (see its own Javadoc: no exposed accessor beyond a
 * defensive copy, a redacted {@code toString}). A restart between offer and accept means the
 * sender needs to re-offer; this is the identical shape of gap {@code SessionManager}'s own
 * Javadoc already names for relay-delivered inbound reception — a real, deliberately out-of-scope
 * limitation, not a silent one. Similarly, {@code file_transfers.local_path} is left {@code null}
 * for now rather than updated at accept time: nothing in this codebase reads it yet (no {@code
 * getFileTransfer}/{@code files.list} exists), and guessing at that method's real needs before it
 * exists would be exactly the kind of premature design this project has consistently avoided
 * elsewhere (see {@code core-storage.StorageService}'s own M6g-1/M6g-2 Javadoc notes for the same
 * instinct applied to read-side gaps).
 */
public final class DefaultFileTransferHandler implements FileTransferHandler, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DefaultFileTransferHandler.class);

    public static final Duration DEFAULT_OUTGOING_TRANSFER_TTL = Duration.ofHours(24);
    // pre-m6h-hardening-plan.md finding C-3: "add a configurable maximum accepted file size,
    // surface offers over it to the UI rather than silently accepting." No UI exists yet to
    // surface a rejection to (see this class's own Javadoc on not designing for a caller that
    // doesn't exist) -- offers over the limit are logged and rejected the same way a duplicate or
    // already-completed offer already is, which is the real, present behavior this can build on
    // once M7 exists. 2 GiB is a starting default, not a researched number -- easy to override via
    // the 4-arg constructor below.
    public static final long DEFAULT_MAX_ACCEPTED_FILE_SIZE_BYTES = 2L * 1024 * 1024 * 1024;
    /** Default chunks requested per window so sender pacing and receiver heap stay bounded. */
    public static final int DEFAULT_CHUNK_WINDOW_SIZE = 32;
    public static final Duration DEFAULT_PAUSED_RETRY_INTERVAL = Duration.ofMinutes(5);
    /** After this many quick reminders, an unconfirmed transfer is nudged at the slower paused interval. */
    private static final int QUICK_NUDGES = 4;

    private final StorageService storage;
    private final DaemonEventListener eventListener;
    private final Duration outgoingTransferTtl;
    private final long maxAcceptedFileSizeBytes;

    // Set once via attach() -- see that method's own Javadoc for why these can't be constructor
    // parameters the same way SessionManager's own ownPeerId/sessions can't be.
    private volatile EncryptAndSend encryptAndSend;
    /**
     * F-7d: bounds on offers the user has not yet accepted. {@code onFileOffer} used to persist a row
     * and a map entry per offer before anyone accepted, so anyone able to message this node could
     * grow both without limit. Offers beyond either cap are dropped (logged, no row, no event);
     * unaccepted offers older than {@code ttl} are cancelled. The 24-hour default matches the
     * sender's own outgoing-transfer TTL: after that the sender no longer has the transfer, so
     * accepting could only strand it. Becomes configuration with A-4a.
     */
    public record PendingOfferLimits(Duration ttl, int maxPerSender, int maxTotal) {
        public static final PendingOfferLimits DEFAULT = new PendingOfferLimits(DEFAULT_OUTGOING_TRANSFER_TTL, 20, 200);

        public PendingOfferLimits {
            Objects.requireNonNull(ttl, "ttl");
            if (ttl.isZero() || ttl.isNegative() || maxPerSender < 1 || maxTotal < 1) {
                throw new IllegalArgumentException("ttl, maxPerSender and maxTotal must all be positive");
            }
        }
    }

    private volatile PendingOfferLimits pendingOfferLimits = PendingOfferLimits.DEFAULT;

    public void setPendingOfferLimits(PendingOfferLimits limits) {
        this.pendingOfferLimits = Objects.requireNonNull(limits, "limits");
    }

    // F-6: strict by default, so a handler nobody configured can never dial a hostile address.
    private volatile DialPolicy dialPolicy = DialPolicy.strict(new DialPolicy.SystemLocalSubnets(), false);
    private volatile Function<PeerId, PeerRoute> routeLookup;
    private volatile int chunkWindowSize = DEFAULT_CHUNK_WINDOW_SIZE;
    private volatile Duration pausedRetryInterval = DEFAULT_PAUSED_RETRY_INTERVAL;
    private volatile PeerId ownPeerId;
    private volatile String ownAddress;

    // Transfers THIS node initiated via SessionManager.sendFile, keyed by transferId -- what's
    // needed to answer a FileChunkRequestPayload when it comes back.
    private final Map<String, OutgoingTransfer> outgoingTransfers = new ConcurrentHashMap<>();
    // Transfers offered TO this node, keyed by transferId -- both pending (outputFile == null,
    // not yet accepted) and accepted/in-progress (outputFile set). Completion state itself lives
    // in storage (missingChunks), not here -- mirrors FileReceiverMain's own ReceivingTransfer.
    private final Map<String, IncomingTransfer> incomingTransfers = new ConcurrentHashMap<>();
    // D-6 / F-11f: bounded FIFO memory of recently cancelled transferIds to stop late chunk loops cleanly.
    private final Set<String> cancelledTransfers = Collections.synchronizedSet(
            Collections.newSetFromMap(new java.util.LinkedHashMap<>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 4096;
                }
            }));

    public DefaultFileTransferHandler(StorageService storage, DaemonEventListener eventListener) {
        this(storage, eventListener, DEFAULT_OUTGOING_TRANSFER_TTL, DEFAULT_MAX_ACCEPTED_FILE_SIZE_BYTES);
    }

    public DefaultFileTransferHandler(StorageService storage, DaemonEventListener eventListener, Duration outgoingTransferTtl) {
        this(storage, eventListener, outgoingTransferTtl, DEFAULT_MAX_ACCEPTED_FILE_SIZE_BYTES);
    }

    public DefaultFileTransferHandler(StorageService storage, DaemonEventListener eventListener,
                                       Duration outgoingTransferTtl, long maxAcceptedFileSizeBytes) {
        this.storage = storage;
        this.eventListener = eventListener;
        this.outgoingTransferTtl = outgoingTransferTtl != null ? outgoingTransferTtl : DEFAULT_OUTGOING_TRANSFER_TTL;
        this.maxAcceptedFileSizeBytes = maxAcceptedFileSizeBytes;
    }

    @Override
    public void setDialPolicy(DialPolicy dialPolicy) {
        this.dialPolicy = Objects.requireNonNull(dialPolicy, "dialPolicy");
    }

    @Override
    public void setRouteLookup(Function<PeerId, PeerRoute> routeLookup) {
        this.routeLookup = routeLookup;
    }

    /** Configures how many missing chunks are requested per batch (tests may use a small value). */
    public void setChunkWindowSize(int chunkWindowSize) {
        if (chunkWindowSize < 1) {
            throw new IllegalArgumentException("chunkWindowSize must be positive: " + chunkWindowSize);
        }
        this.chunkWindowSize = chunkWindowSize;
    }

    @Override
    public void attach(EncryptAndSend encryptAndSend, PeerId ownPeerId, String ownAddress) {
        this.encryptAndSend = encryptAndSend;
        this.ownPeerId = ownPeerId;
        this.ownAddress = ownAddress;
        // F-7d: an offer is only ever held in memory, so one still OFFERED in the database from a
        // previous run can never be accepted now. Cancel those past the TTL rather than leave them
        // "pending" forever. A storage failure here must not stop the daemon starting.
        try {
            int cancelled = storage.cancelStaleOfferedTransfers(
                    System.currentTimeMillis() - pendingOfferLimits.ttl().toMillis());
            if (cancelled > 0) {
                log.info("cancelled {} stale unaccepted offer(s) from a previous run", cancelled);
            }
        } catch (RuntimeException e) {
            log.warn("could not clean up stale offers at startup: {}", e.getMessage());
        }
        restoreTransfers();
    }

    public void setPausedRetryInterval(Duration interval) {
        this.pausedRetryInterval = Objects.requireNonNull(interval, "interval");
    }

    /** Reloads unfinished transfers. Nothing is sent here: the housekeeping sweep does that. */
    private void restoreTransfers() {
        try {
            for (ResumableTransfer saved : storage.resumableTransfers()) {
                try {
                    if ("OUTGOING".equals(saved.transfer().direction())) {
                        restoreOutgoing(saved);
                    } else {
                        restoreIncoming(saved);
                    }
                } catch (RuntimeException e) {
                    log.warn("could not restore transfer {}: {}", saved.transfer().transferId(), e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            log.warn("could not restore unfinished transfers: {}", e.getMessage());
        }
    }

    private void restoreOutgoing(ResumableTransfer saved) {
        FileTransfer meta = saved.transfer();
        Path source = meta.localPath() != null ? Path.of(meta.localPath()) : null;
        boolean usable;
        try {
            usable = meta.peerId() != null && source != null && Files.isRegularFile(source)
                    && Files.size(source) == meta.fileSize();
        } catch (IOException e) {
            usable = false;
        }
        if (!usable || meta.createdAt() < System.currentTimeMillis() - outgoingTransferTtl.toMillis()) {
            storage.updateTransferState(meta.transferId(), TransferState.FAILED);
            storage.saveTransferKey(meta.transferId(), null, null);
            return;
        }
        OutgoingTransfer transfer = new OutgoingTransfer(source, FileKey.fromBytes(saved.fileKey()), meta.fileHash(),
                meta.chunkSize(), meta.totalChunks(), meta.peerId(), null, null);
        transfer.restored = true;
        // Chunks may all have gone out before the restart with only the confirmation missing.
        transfer.mayAwaitConfirmation = meta.state() != TransferState.OFFERED;
        outgoingTransfers.put(meta.transferId(), transfer);
    }

    private void restoreIncoming(ResumableTransfer saved) {
        FileTransfer meta = saved.transfer();
        String transferId = meta.transferId();
        if (meta.state() == TransferState.FAILED || meta.peerId() == null) {
            storage.saveTransferKey(transferId, null, null);
            return;
        }
        IncomingTransfer transfer = new IncomingTransfer(meta.peerId(), saved.peerAddress(), meta.fileName(),
                meta.fileHash(), meta.totalChunks(), meta.chunkSize(), FileKey.fromBytes(saved.fileKey()),
                meta.createdAt());
        if (meta.localPath() == null) {
            incomingTransfers.put(transferId, transfer); // still waiting for the user to accept
            return;
        }
        transfer.outputFile = Path.of(meta.localPath());
        transfer.stagingFile = stagingPathFor(transfer.outputFile);
        transfer.lastActivityEpochMs = System.currentTimeMillis();
        incomingTransfers.put(transferId, transfer);

        List<Integer> missing = storage.missingChunks(transferId, meta.totalChunks());
        if (missing.isEmpty()) {
            completeTransfer(transferId, transfer); // stopped between the last chunk and the hash check
            return;
        }
        if (missing.size() < meta.totalChunks() && !Files.exists(transfer.stagingFile)) {
            storage.resetChunkState(transferId); // the partial file is gone, so fetch everything again
            missing = storage.missingChunks(transferId, meta.totalChunks());
        }
        storage.updateTransferState(transferId, TransferState.IN_PROGRESS);
        synchronized (transfer) {
            transfer.pendingRequestQueue.addAll(missing);
        }
    }

    @Override
    public void registerOutgoingTransfer(String transferId, Path sourceFile, FileKey fileKey, int chunkSize,
                                          PeerId targetPeerId, String targetDirectMultiaddr, String targetRelayMultiaddr) {
        String computedHash = FileChunker.sha256HexOfFile(sourceFile);
        registerOutgoingTransfer(transferId, sourceFile, fileKey, computedHash, chunkSize,
                targetPeerId, targetDirectMultiaddr, targetRelayMultiaddr);
    }

    @Override
    public void registerOutgoingTransfer(String transferId, Path sourceFile, FileKey fileKey, String fileHash,
                                          int chunkSize, PeerId targetPeerId, String targetDirectMultiaddr,
                                          String targetRelayMultiaddr) {
        evictExpiredOutgoingTransfers();
        // totalChunks computed from the real, local source file's actual size -- not trusted from
        // any caller-supplied value -- specifically so onFileChunkRequest below has something
        // authoritative to bounds-check a peer's requested indices against. See that method's own
        // comment on why this exists.
        long sourceFileSize;
        try {
            sourceFileSize = Files.size(sourceFile);
        } catch (IOException e) {
            throw new RuntimeException("Failed to read size of outgoing transfer source file " + sourceFile, e);
        }
        int totalChunks = FileChunker.chunkCount(sourceFileSize, chunkSize);
        outgoingTransfers.put(transferId, new OutgoingTransfer(
                sourceFile, fileKey, fileHash, chunkSize, totalChunks, targetPeerId, targetDirectMultiaddr, targetRelayMultiaddr));
        PeerId localPeer = this.ownPeerId;
        if (storage != null && localPeer != null && targetPeerId != null) {
            try {
                String conversationId = ConversationIds.direct(localPeer, targetPeerId);
                storage.saveFileMetadata(new FileTransfer(
                        transferId, conversationId, sourceFile.getFileName().toString(),
                        sourceFileSize, fileHash, chunkSize, totalChunks,
                        TransferState.OFFERED, sourceFile.toAbsolutePath().toString(),
                        System.currentTimeMillis(), "OUTGOING", targetPeerId));
                storage.saveTransferKey(transferId, fileKey.bytes(), null);
            } catch (RuntimeException e) {
                log.debug("could not persist outgoing transfer metadata for {}: {}", transferId, e.getMessage());
            }
        }
    }

    @Override
    public void abandonOutgoingTransfer(String transferId) {
        OutgoingTransfer transfer = outgoingTransfers.remove(transferId);
        if (transfer == null) {
            return;
        }
        if (storage != null) {
            storage.updateTransferState(transferId, TransferState.FAILED);
            storage.saveTransferKey(transferId, null, null);
        }
        eventListener.onFileTransferProgress(transferId, 0, transfer.totalChunks, TransferState.FAILED);
    }

    private void evictExpiredOutgoingTransfers() {
        long cutoff = System.currentTimeMillis() - outgoingTransferTtl.toMillis();
        for (var entry : outgoingTransfers.entrySet()) {
            OutgoingTransfer transfer = entry.getValue();
            if (transfer.lastActivityEpochMs >= cutoff || !outgoingTransfers.remove(entry.getKey(), transfer)) {
                continue;
            }
            synchronized (transfer) {
                if (!transfer.confirmed && storage != null) {
                    storage.updateTransferState(entry.getKey(), TransferState.FAILED);
                    eventListener.onFileTransferProgress(entry.getKey(), 0, transfer.totalChunks, TransferState.FAILED);
                }
            }
        }
    }

    private void evictStaleIncomingTransfers() {
        long cutoff = System.currentTimeMillis() - outgoingTransferTtl.toMillis();
        for (var entry : incomingTransfers.entrySet()) {
            IncomingTransfer transfer = entry.getValue();
            if (transfer.outputFile == null || transfer.lastActivityEpochMs >= cutoff) {
                continue;
            }
            synchronized (transfer) {
                if (incomingTransfers.remove(entry.getKey(), transfer)) {
                    closeStagingHandle(transfer);
                } else {
                    continue;
                }
            }
            storage.updateTransferState(entry.getKey(), TransferState.FAILED);
            eventListener.onFileTransferProgress(entry.getKey(), 0, transfer.totalChunks, TransferState.FAILED);
        }
    }

    @Override
    public void onFileOffer(PeerId sender, FileOfferPayload offer) {
        String rejection = validateOffer(offer);
        if (rejection != null) {
            log.warn("rejecting offer {} from {}: {}", offer.transferId(), sender, rejection);
            return;
        }

        IncomingTransfer existing = incomingTransfers.get(offer.transferId());
        if (existing != null && existing.outputFile != null) {
            log.debug("duplicate offer for already-accepted transfer {} - ignoring", offer.transferId());
            return;
        }

        expirePendingOffers();
        IncomingTransfer pending = incomingTransfers.get(offer.transferId());
        if (pending != null && !pending.senderPeerId.equals(sender)) {
            log.warn("offer {} from {} collides with a pending offer from {} - ignoring",
                    offer.transferId(), sender, pending.senderPeerId);
            return;
        }
        if (pending == null) {
            PendingOfferLimits limits = pendingOfferLimits;
            int pendingFromSender = 0;
            int pendingTotal = 0;
            for (IncomingTransfer t : incomingTransfers.values()) {
                if (t.outputFile == null) {
                    pendingTotal++;
                    if (t.senderPeerId.equals(sender)) {
                        pendingFromSender++;
                    }
                }
            }
            if (pendingFromSender >= limits.maxPerSender()) {
                log.warn("dropping offer {} from {}: {} unaccepted offers already pending from this peer (cap {})",
                        offer.transferId(), sender, pendingFromSender, limits.maxPerSender());
                return;
            }
            if (pendingTotal >= limits.maxTotal()) {
                log.warn("dropping offer {} from {}: {} unaccepted offers already pending in total (cap {})",
                        offer.transferId(), sender, pendingTotal, limits.maxTotal());
                return;
            }
        }

        TransferState persistedState = storage.getTransferState(offer.transferId());
        if (persistedState == TransferState.COMPLETED) {
            log.debug("duplicate offer for already-COMPLETED transfer {} - ignoring", offer.transferId());
            return;
        }
        if (persistedState == TransferState.FAILED) {
            log.info("re-offer for previously-FAILED transfer {} - resetting chunk state for retry", offer.transferId());
            storage.resetChunkState(offer.transferId());
        }

        IncomingTransfer transfer = new IncomingTransfer(
                sender, offer.senderAddress(), offer.fileName(), offer.fileHash(),
                offer.totalChunks(), offer.chunkSize(), FileKey.fromBytes(offer.fileKey()));
        incomingTransfers.put(offer.transferId(), transfer);

        String conversationId = ConversationIds.direct(ownPeerId, sender);
        storage.saveFileMetadata(new FileTransfer(
                offer.transferId(), conversationId, offer.fileName(), offer.fileSize(), offer.fileHash(),
                offer.chunkSize(), offer.totalChunks(), TransferState.OFFERED, null,
                System.currentTimeMillis(), "INCOMING", sender));
        storage.saveTransferKey(offer.transferId(), offer.fileKey(), offer.senderAddress());

        log.info("offer received: \"{}\" ({} bytes, {} chunks) from {} - awaiting accept",
                offer.fileName(), offer.fileSize(), offer.totalChunks(), sender);

        eventListener.onFileOfferReceived(offer.transferId(), sender, offer.fileName(), offer.fileSize());
    }

    /**
     * pre-m6h-hardening-plan.md finding C-3: {@code FileOfferPayload} is entirely wire-supplied,
     * entirely attacker-controlled, and until this fix, entirely trusted. {@code totalChunks} in
     * particular flows straight into {@code storage.missingChunks(transferId, totalChunks)} both
     * here (indirectly, via the {@link IncomingTransfer} this creates) and in {@link
     * #acceptFileTransfer} — an offer claiming a multi-billion {@code totalChunks} would have
     * made that call build a multi-billion-entry result before a single byte of the file ever
     * existed. Returns a human-readable rejection reason, or {@code null} if the offer is
     * internally consistent and within configured bounds. Deliberately returns a reason rather
     * than throwing: an invalid offer from a peer is an expected, not exceptional, condition —
     * same treatment {@link #onFileOffer} already gives a duplicate or already-completed offer.
     */
    private String validateOffer(FileOfferPayload offer) {
        if (offer.chunkSize() < FileChunker.MIN_CHUNK_SIZE_BYTES || offer.chunkSize() > FileChunker.MAX_CHUNK_SIZE_BYTES) {
            return "chunkSize " + offer.chunkSize() + " outside allowed range ["
                    + FileChunker.MIN_CHUNK_SIZE_BYTES + ", " + FileChunker.MAX_CHUNK_SIZE_BYTES + "]";
        }
        // F-13a: zero is allowed here on purpose -- a zero-byte file has zero chunks. Whether a
        // given zero is legitimate is decided by the consistency check below, which only accepts
        // totalChunks == 0 when fileSize == 0 (and rejects 0 for any non-empty file).
        if (offer.totalChunks() < 0) {
            return "totalChunks " + offer.totalChunks() + " is negative";
        }
        if (offer.fileSize() < 0) {
            return "fileSize " + offer.fileSize() + " is negative";
        }
        if (offer.fileSize() > maxAcceptedFileSizeBytes) {
            return "fileSize " + offer.fileSize() + " exceeds configured maximum " + maxAcceptedFileSizeBytes;
        }
        // Reuses the same ceil-div FileChunker.chunkCount already uses to compute totalChunks on
        // the sending side, rather than duplicating the formula -- so an offer is only accepted
        // if it's consistent with what an honest sender would itself have computed.
        int expectedTotalChunks = FileChunker.chunkCount(offer.fileSize(), offer.chunkSize());
        if (offer.totalChunks() != expectedTotalChunks) {
            return "totalChunks " + offer.totalChunks() + " inconsistent with fileSize/chunkSize (expected "
                    + expectedTotalChunks + ")";
        }
        return null;
    }

    /**
     * See {@link FileTransferHandler#acceptFileTransfer}'s own Javadoc for the contract. Computes
     * missing chunks from storage, not an assumption of "none yet" — the same {@code
     * missingChunks} call {@code FileReceiverMain} used for M4d's resume property applies
     * unchanged here: if this {@code transferId} already has chunks marked received from before a
     * restart (the sender re-offered, this handler rebuilt a fresh {@code IncomingTransfer}, but
     * {@code file_chunk_state} itself survived), only the genuinely still-missing chunks get
     * requested.
     */
    /**
     * F-7d: cancels every unaccepted offer older than the configured TTL -- removes its map entry,
     * marks it {@code CANCELLED} and announces that -- and returns how many it cancelled. Accepted
     * and in-progress transfers are never touched. Runs on every incoming offer and every accept;
     * public so the daemon's scheduler (DaemonMain) can also call it periodically.
     */
    public int expirePendingOffers() {
        long cutoff = System.currentTimeMillis() - pendingOfferLimits.ttl().toMillis();
        int expired = 0;
        for (var entry : incomingTransfers.entrySet()) {
            IncomingTransfer transfer = entry.getValue();
            if (transfer.outputFile != null || transfer.offeredAtEpochMs >= cutoff) {
                continue;
            }
            // Re-check under the same lock acceptFileTransfer uses, so an accept racing the expiry
            // either wins (and the transfer is left alone) or loses (and is told it expired) -- never both.
            synchronized (transfer) {
                if (transfer.outputFile != null || !incomingTransfers.remove(entry.getKey(), transfer)) {
                    continue;
                }
            }
            storage.updateTransferState(entry.getKey(), TransferState.CANCELLED);
            eventListener.onFileTransferProgress(entry.getKey(), 0, transfer.totalChunks, TransferState.CANCELLED);
            log.info("offer {} from {} expired unaccepted - cancelled", entry.getKey(), transfer.senderPeerId);
            expired++;
        }
        return expired;
    }

    @Override
    public void acceptFileTransfer(String transferId, Path savePath) {
        expirePendingOffers(); // F-7d: an offer past its TTL is gone, exactly as if it were unknown
        evictStaleIncomingTransfers();
        IncomingTransfer transfer = incomingTransfers.get(transferId);
        if (transfer == null) {
            log.debug("acceptFileTransfer for unknown/expired offer {} - ignoring", transferId);
            return;
        }
        synchronized (transfer) {
            if (transfer.outputFile != null) {
                log.debug("acceptFileTransfer called for already-accepted transfer {} - ignoring", transferId);
                return;
            }
            if (incomingTransfers.get(transferId) != transfer) {
                log.debug("acceptFileTransfer for offer {} that expired meanwhile - ignoring", transferId);
                return;
            }
            transfer.outputFile = savePath;
            transfer.stagingFile = stagingPathFor(savePath);
        }
        storage.updateTransferLocalPath(transferId, savePath.toAbsolutePath().toString());
        storage.updateTransferState(transferId, TransferState.ACCEPTED);

        List<Integer> missing = storage.missingChunks(transferId, transfer.totalChunks);
        if (missing.isEmpty()) {
            completeTransfer(transferId, transfer);
            return;
        }

        synchronized (transfer) {
            transfer.pendingRequestQueue.clear();
            transfer.pendingRequestQueue.addAll(missing);
            transfer.activeWindow.clear();
        }
        storage.updateTransferState(transferId, TransferState.IN_PROGRESS);
        drainWindowRequests(transferId, transfer);
    }

    @Override
    public boolean cancelFileTransfer(String transferId) {
        if (transferId == null || transferId.isBlank()) {
            return false;
        }
        cancelledTransfers.add(transferId);
        OutgoingTransfer outgoing = outgoingTransfers.remove(transferId);
        if (outgoing != null) {
            outgoing.cancelled = true;
            int sentCount;
            synchronized (outgoing.sentChunkIndices) {
                sentCount = Math.min(outgoing.totalChunks, outgoing.sentChunkIndices.size());
            }
            storage.updateTransferState(transferId, TransferState.CANCELLED);
            eventListener.onFileTransferProgress(transferId, sentCount, outgoing.totalChunks, TransferState.CANCELLED);
            return true;
        }
        IncomingTransfer incoming = incomingTransfers.remove(transferId);
        if (incoming != null) {
            int receivedCount = 0;
            synchronized (incoming) {
                incoming.cancelled = true;
                incoming.pendingRequestQueue.clear();
                incoming.activeWindow.clear();
                closeStagingHandle(incoming);
                if (incoming.stagingFile != null) {
                    try {
                        Files.deleteIfExists(incoming.stagingFile);
                    } catch (IOException ignored) {
                        // best-effort cleanup
                    }
                }
            }
            try {
                receivedCount = Math.min(incoming.totalChunks, storage.countReceivedChunks(transferId));
            } catch (RuntimeException ignored) {
                // ignore if not tracked yet
            }
            storage.updateTransferState(transferId, TransferState.CANCELLED);
            eventListener.onFileTransferProgress(transferId, receivedCount, incoming.totalChunks, TransferState.CANCELLED);
            return true;
        }
        TransferState existingState = storage.getTransferState(transferId);
        if (existingState != null
                && existingState != TransferState.COMPLETED
                && existingState != TransferState.FAILED
                && existingState != TransferState.CANCELLED) {
            storage.updateTransferState(transferId, TransferState.CANCELLED);
            eventListener.onFileTransferProgress(transferId, 0, 0, TransferState.CANCELLED);
            return true;
        }
        return false;
    }

    private void drainWindowRequests(String transferId, IncomingTransfer transfer) {
        while (true) {
            int[] batch;
            synchronized (transfer) {
                if (transfer.dispatchingWindow) {
                    return;
                }
                if (!transfer.activeWindow.isEmpty() || transfer.pendingRequestQueue.isEmpty()) {
                    return;
                }
                int limit = chunkWindowSize;
                List<Integer> polled = new java.util.ArrayList<>(limit);
                while (polled.size() < limit && !transfer.pendingRequestQueue.isEmpty()) {
                    Integer nextIndex = transfer.pendingRequestQueue.pollFirst();
                    polled.add(nextIndex);
                    transfer.activeWindow.add(nextIndex);
                }
                batch = polled.stream().mapToInt(Integer::intValue).toArray();
                transfer.dispatchingWindow = true;
                transfer.lastWindowRequestEpochMs = System.currentTimeMillis();
                transfer.windowRetryAttempts = 0;
            }
            try {
                FileChunkRequestPayload request = new FileChunkRequestPayload(transferId, batch);
                // F-6: prefer verified discovery route if present and valid; otherwise validate
                // message-embedded senderAddress and fall back to relay when refused.
                PeerRoute route = routeLookup != null ? routeLookup.apply(transfer.senderPeerId) : null;
                String dialAddress = dialPolicy.filterPreferred(
                        transfer.senderPeerId,
                        route != null ? route.directMultiaddr() : null,
                        transfer.senderAddress,
                        "file chunk request");
                String relayAddress = route != null ? route.relayMultiaddr() : null;
                encryptAndSend.encryptAndSend(transfer.senderPeerId, dialAddress, relayAddress, request);
            } finally {
                synchronized (transfer) {
                    transfer.dispatchingWindow = false;
                }
            }
        }
    }

    /**
     * Periodically invoked by {@code DaemonMain} to re-request chunks for in-progress transfers
     * whose active window stalled (e.g. due to a transient relay/direct drop), or fail the transfer
     * cleanly once {@code maxRetries} is exhausted.
     */
    public int retryStalledIncomingWindows(long stallThresholdMs, int maxRetries) {
        if (encryptAndSend == null || stallThresholdMs <= 0) {
            return 0;
        }
        evictStaleIncomingTransfers(); // gives up on transfers idle for the whole TTL
        long now = System.currentTimeMillis();
        int retried = 0;
        for (var entry : incomingTransfers.entrySet()) {
            String transferId = entry.getKey();
            IncomingTransfer transfer = entry.getValue();
            boolean queuedOnly;
            synchronized (transfer) {
                queuedOnly = !transfer.cancelled && transfer.outputFile != null && !transfer.dispatchingWindow
                        && transfer.activeWindow.isEmpty() && !transfer.pendingRequestQueue.isEmpty();
            }
            if (queuedOnly) {
                drainWindowRequests(transferId, transfer); // restored after a restart
                retried++;
                continue;
            }
            int[] toRetry = null;
            boolean justPaused = false;
            synchronized (transfer) {
                if (transfer.cancelled || transfer.outputFile == null || transfer.dispatchingWindow
                        || transfer.activeWindow.isEmpty()) {
                    continue;
                }
                long wait = transfer.paused ? pausedRetryInterval.toMillis() : stallThresholdMs;
                long lastSignal = Math.max(transfer.lastActivityEpochMs, transfer.lastWindowRequestEpochMs);
                if (now - lastSignal < wait) {
                    continue;
                }
                transfer.lastWindowRequestEpochMs = now;
                if (!transfer.paused && transfer.windowRetryAttempts >= maxRetries) {
                    transfer.paused = true;
                    justPaused = true;
                    closeStagingHandle(transfer);
                } else {
                    transfer.windowRetryAttempts++;
                    toRetry = transfer.activeWindow.stream().sorted().mapToInt(Integer::intValue).toArray();
                }
            }
            if (justPaused) {
                int received = Math.min(transfer.totalChunks, storage.countReceivedChunks(transferId));
                storage.updateTransferState(transferId, TransferState.PAUSED);
                eventListener.onFileTransferProgress(transferId, received, transfer.totalChunks, TransferState.PAUSED);
                log.info("incoming transfer {} paused: the sender is not answering", transferId);
            } else if (toRetry != null && toRetry.length > 0) {
                PeerRoute route = routeLookup != null ? routeLookup.apply(transfer.senderPeerId) : null;
                String dialAddress = dialPolicy.filterPreferred(
                        transfer.senderPeerId,
                        route != null ? route.directMultiaddr() : null,
                        transfer.senderAddress,
                        "file chunk window retry");
                String relayAddress = route != null ? route.relayMultiaddr() : null;
                encryptAndSend.encryptAndSend(
                        transfer.senderPeerId, dialAddress, relayAddress, new FileChunkRequestPayload(transferId, toRetry));
                retried++;
            }
        }
        return retried;
    }

    /**
     * Resends the last chunk of a transfer that has gone out in full but was never confirmed. A
     * receiver that already has the file answers with the confirmation again.
     */
    public int nudgeUnconfirmedOutgoing(long stallThresholdMs) {
        if (encryptAndSend == null || stallThresholdMs <= 0) {
            return 0;
        }
        evictExpiredOutgoingTransfers();
        long now = System.currentTimeMillis();
        int nudged = 0;
        for (var entry : outgoingTransfers.entrySet()) {
            OutgoingTransfer transfer = entry.getValue();
            if (transfer.confirmed || transfer.cancelled || transfer.totalChunks == 0
                    || transfer.nudges >= QUICK_NUDGES * 3) {
                continue;
            }
            boolean allSent;
            synchronized (transfer.sentChunkIndices) {
                allSent = transfer.sentChunkIndices.size() >= transfer.totalChunks
                        || (transfer.mayAwaitConfirmation && transfer.sentChunkIndices.isEmpty());
            }
            long wait = transfer.nudges < QUICK_NUDGES ? stallThresholdMs : pausedRetryInterval.toMillis();
            if (!allSent || now - Math.max(transfer.lastActivityEpochMs, transfer.lastNudgeEpochMs) < wait) {
                continue;
            }
            transfer.nudges++;
            transfer.lastNudgeEpochMs = now;
            try {
                sendChunk(entry.getKey(), transfer, transfer.totalChunks - 1);
                nudged++;
            } catch (RuntimeException e) {
                log.warn("could not nudge transfer {}: {}", entry.getKey(), e.getMessage());
            }
        }
        return nudged;
    }

    private CompletableFuture<ConnectivityStatus> sendChunk(String transferId, OutgoingTransfer transfer,
                                                            int chunkIndex) {
        byte[] plaintextChunk = FileChunker.readChunk(transfer.sourceFile, chunkIndex, transfer.chunkSize);
        byte[] aad = ChunkCipher.aad(transferId, transfer.fileHash, chunkIndex, transfer.chunkSize);
        EncryptedChunk encrypted = ChunkCipher.encrypt(transfer.fileKey, chunkIndex, plaintextChunk, aad);
        FileChunkPayload payload = new FileChunkPayload(
                transferId, chunkIndex, encrypted.nonce(), encrypted.ciphertext());
        String direct = transfer.targetDirectMultiaddr;
        String relay = transfer.targetRelayMultiaddr;
        if (transfer.restored && routeLookup != null) {
            PeerRoute route = routeLookup.apply(transfer.targetPeerId);
            if (route != null) {
                direct = route.directMultiaddr();
                relay = route.relayMultiaddr();
            }
        }
        log.debug("sending chunk {}", chunkIndex);
        return encryptAndSend.encryptAndSend(transfer.targetPeerId,
                dialPolicy.filterRoute(transfer.targetPeerId, direct, "file chunk"), relay, payload);
    }

    /** The receiver has the whole file and its hash matched: only now is an outgoing transfer complete. */
    private void confirmDelivery(PeerId sender, String transferId) {
        OutgoingTransfer active = outgoingTransfers.get(transferId);
        int totalChunks;
        if (active != null) {
            if (!active.targetPeerId.equals(sender)) {
                log.warn("confirmation for transfer {} from {}, which is not its recipient - ignoring",
                        transferId, sender);
                return;
            }
            totalChunks = active.totalChunks;
            synchronized (active) {
                active.confirmed = true;
                if (storage != null) {
                    storage.updateTransferState(transferId, TransferState.COMPLETED);
                }
                eventListener.onFileTransferProgress(transferId, totalChunks, totalChunks, TransferState.COMPLETED);
            }
            outgoingTransfers.remove(transferId, active);
            return;
        }
        FileTransfer saved = storage != null ? storage.getFileTransfer(transferId) : null;
        if (saved == null || !"OUTGOING".equals(saved.direction()) || !sender.equals(saved.peerId())
                || saved.state() == TransferState.COMPLETED || saved.state() == TransferState.CANCELLED) {
            return;
        }
        totalChunks = saved.totalChunks();
        storage.updateTransferState(transferId, TransferState.COMPLETED);
        eventListener.onFileTransferProgress(transferId, totalChunks, totalChunks, TransferState.COMPLETED);
    }

    private void sendCompletionConfirmation(String transferId, PeerId sender, String senderAddress) {
        if (encryptAndSend == null) {
            return;
        }
        try {
            PeerRoute route = routeLookup != null ? routeLookup.apply(sender) : null;
            String dialAddress = dialPolicy.filterPreferred(
                    sender, route != null ? route.directMultiaddr() : null, senderAddress,
                    "file completion confirmation");
            String relayAddress = route != null ? route.relayMultiaddr() : null;
            encryptAndSend.encryptAndSend(
                    sender, dialAddress, relayAddress, new FileChunkRequestPayload(transferId, new int[0]));
        } catch (RuntimeException e) {
            log.warn("could not confirm transfer {} to its sender: {}", transferId, e.getMessage());
        }
    }

    @Override
    public void onFileChunkRequest(PeerId sender, FileChunkRequestPayload request) {
        if (request.missingChunkIndices().length == 0) {
            confirmDelivery(sender, request.transferId());
            return;
        }
        OutgoingTransfer transfer = outgoingTransfers.get(request.transferId());
        if (transfer == null) {
            log.debug("chunk request for unknown transfer {} - ignoring", request.transferId());
            return;
        }
        if (!transfer.targetPeerId.equals(sender)) {
            log.warn("chunk request for transfer {} from {}, which is not the peer it was offered to - ignoring",
                    request.transferId(), sender);
            return;
        }
        transfer.lastActivityEpochMs = System.currentTimeMillis();
        log.debug("chunk request received: {} chunk(s) requested", request.missingChunkIndices().length);
        int requestedValidCount = 0;
        int maxValidIndex = -1;
        for (int chunkIndex : request.missingChunkIndices()) {
            if (chunkIndex >= 0 && chunkIndex < transfer.totalChunks) {
                requestedValidCount++;
                if (chunkIndex > maxValidIndex) {
                    maxValidIndex = chunkIndex;
                }
            }
        }
        if (transfer.restored) {
            // The receiver asks in ascending order, so everything below its first request has arrived.
            int lowest = Arrays.stream(request.missingChunkIndices()).min().orElse(0);
            synchronized (transfer.sentChunkIndices) {
                if (transfer.sentChunkIndices.isEmpty()) {
                    for (int i = 0; i < Math.min(lowest, transfer.totalChunks); i++) {
                        transfer.sentChunkIndices.add(i);
                    }
                }
            }
        }
        final int validInBatch = requestedValidCount;
        final int batchMaxIndex = maxValidIndex;
        AtomicInteger sentInBatch = new AtomicInteger(0);
        AtomicBoolean anyUnreachable = new AtomicBoolean(false);

        CompletableFuture<?> chain = CompletableFuture.completedFuture(null);
        for (int chunkIndex : request.missingChunkIndices()) {
            if (chunkIndex < 0 || chunkIndex >= transfer.totalChunks) {
                log.warn("ignoring out-of-range chunk request: index={} totalChunks={} transferId={}",
                        chunkIndex, transfer.totalChunks, request.transferId());
                continue;
            }
            chain = chain.thenCompose(ignored -> {
                if (transfer.cancelled || cancelledTransfers.contains(request.transferId())) {
                    return CompletableFuture.completedFuture(null);
                }
                return sendChunk(request.transferId(), transfer, chunkIndex)
                        .thenAccept(status -> {
                            if (status == ConnectivityStatus.UNREACHABLE) {
                                anyUnreachable.set(true);
                                return;
                            }
                            sentInBatch.incrementAndGet();
                            int current;
                            synchronized (transfer.sentChunkIndices) {
                                transfer.sentChunkIndices.add(chunkIndex);
                                current = Math.min(transfer.totalChunks, transfer.sentChunkIndices.size());
                            }
                            synchronized (transfer) {
                                if (!transfer.confirmed) {
                                    eventListener.onFileTransferProgress(request.transferId(), current,
                                            transfer.totalChunks, TransferState.IN_PROGRESS);
                                }
                            }
                        });
            });
        }
        // Also found alongside C-3: `chain` was never given an exceptionally() handler anywhere,
        // so a failure partway through (a bad read, a send failure) completed that stage
        // exceptionally and silently -- no log line, nothing. Not a security fix by itself, but
        // directly adjacent to code this fix already touches, and cheap to close at the same time.
        if (requestedValidCount > 0) {
            boolean intermediateWindow = validInBatch >= chunkWindowSize && batchMaxIndex < transfer.totalChunks - 1;
            chain.thenRun(() -> {
                int current;
                synchronized (transfer.sentChunkIndices) {
                    current = Math.min(transfer.totalChunks, transfer.sentChunkIndices.size());
                }
                // Holding the lock keeps a late update from overwriting the receiver's confirmation.
                synchronized (transfer) {
                    if (transfer.confirmed) {
                        return;
                    }
                    if (transfer.cancelled || anyUnreachable.get()) {
                        TransferState failOrCancel = transfer.cancelled ? TransferState.CANCELLED : TransferState.FAILED;
                        if (storage != null) {
                            storage.updateTransferState(request.transferId(), failOrCancel);
                        }
                        eventListener.onFileTransferProgress(
                                request.transferId(), current, transfer.totalChunks, failOrCancel);
                        return;
                    }
                    if (storage != null) {
                        storage.updateTransferState(request.transferId(), TransferState.IN_PROGRESS);
                    }
                    if (!intermediateWindow) {
                        eventListener.onFileTransferProgress(
                                request.transferId(), current, transfer.totalChunks, TransferState.IN_PROGRESS);
                    }
                }
            }).exceptionally(ex -> {
                log.warn("chunk-send chain for transfer {} failed", request.transferId(), ex);
                int current;
                synchronized (transfer.sentChunkIndices) {
                    current = Math.min(transfer.totalChunks, transfer.sentChunkIndices.size());
                }
                eventListener.onFileTransferProgress(
                        request.transferId(), current, transfer.totalChunks, TransferState.FAILED);
                return null;
            });
        }
    }

    @Override
    public void onFileChunk(PeerId sender, FileChunkPayload chunk) {
        IncomingTransfer transfer = incomingTransfers.get(chunk.transferId());
        if (transfer == null) {
            FileTransfer saved = storage.getFileTransfer(chunk.transferId());
            if (saved != null && "INCOMING".equals(saved.direction()) && saved.state() == TransferState.COMPLETED
                    && sender.equals(saved.peerId())) {
                sendCompletionConfirmation(chunk.transferId(), sender, null); // ours was lost
                return;
            }
        }
        if (transfer == null || transfer.cancelled || cancelledTransfers.contains(chunk.transferId())) {
            log.debug("chunk for unknown/cancelled transfer {} - ignoring", chunk.transferId());
            return;
        }
        transfer.lastActivityEpochMs = System.currentTimeMillis();
        if (!transfer.senderPeerId.equals(sender)) {
            log.warn("chunk for transfer {} from {}, which is not the peer that offered it - ignoring",
                    chunk.transferId(), sender);
            return;
        }

        Path destination;
        synchronized (transfer) {
            destination = transfer.outputFile;
        }
        if (destination == null) {
            log.debug("chunk for not-yet-accepted transfer {} - ignoring", chunk.transferId());
            return;
        }

        if (chunk.chunkIndex() < 0 || chunk.chunkIndex() >= transfer.totalChunks) {
            log.warn("rejecting chunk with out-of-range index={} totalChunks={} transferId={}",
                    chunk.chunkIndex(), transfer.totalChunks, chunk.transferId());
            return;
        }

        EncryptedChunk encrypted = new EncryptedChunk(chunk.chunkIndex(), chunk.nonce(), chunk.ciphertext());
        byte[] aad = ChunkCipher.aad(chunk.transferId(), transfer.fileHash, chunk.chunkIndex(), transfer.chunkSize);
        byte[] plaintext = ChunkCipher.decrypt(transfer.fileKey, encrypted, aad);

        if (plaintext.length > transfer.chunkSize) {
            log.warn("rejecting chunk {}: decrypted length {} exceeds chunkSize {} transferId={}",
                    chunk.chunkIndex(), plaintext.length, transfer.chunkSize, chunk.transferId());
            return;
        }

        try {
            writeChunkToStaging(transfer, chunk.chunkIndex(), plaintext);
        } catch (Exception e) {
            log.warn("FAILED to write chunk {} to disk", chunk.chunkIndex(), e);
            return;
        }

        storage.markChunkReceived(chunk.transferId(), chunk.chunkIndex());
        int received = Math.min(transfer.totalChunks, storage.countReceivedChunks(chunk.transferId()));
        boolean resumed;
        synchronized (transfer) {
            transfer.activeWindow.remove(chunk.chunkIndex());
            transfer.windowRetryAttempts = 0;
            resumed = transfer.paused;
            transfer.paused = false;
        }
        if (resumed) {
            storage.updateTransferState(chunk.transferId(), TransferState.IN_PROGRESS);
        }

        log.debug("chunk {} received, decrypted, and written to disk ({}/{})",
                chunk.chunkIndex(), received, transfer.totalChunks);
        eventListener.onFileTransferProgress(chunk.transferId(), received, transfer.totalChunks, TransferState.IN_PROGRESS);

        if (received >= transfer.totalChunks
                && storage.missingChunks(chunk.transferId(), transfer.totalChunks).isEmpty()) {
            completeTransfer(chunk.transferId(), transfer);
            return;
        }
        drainWindowRequests(chunk.transferId(), transfer);
    }

    private void completeTransfer(String transferId, IncomingTransfer transfer) {
        Path destination;
        Path partFile;
        synchronized (transfer) {
            destination = transfer.outputFile;
            partFile = transfer.stagingFile;
            closeStagingHandle(transfer);
        }
        boolean verified = false;
        try {
            Path hashSource;
            if (destination != null && destination.getParent() != null) {
                Files.createDirectories(destination.getParent());
            }
            if (destination != null && transfer.totalChunks == 0) {
                // F-13a: a zero-byte file never receives a chunk, so nothing ever wrote the
                // destination. Create it empty, or truncate it if the user chose an existing
                // file -- the same "accepted content replaces the destination" contract a
                // non-empty transfer has. The hash check below then verifies the empty hash.
                Files.write(destination, new byte[0]);
                hashSource = destination;
            } else if (partFile != null && Files.exists(partFile)) {
                hashSource = partFile;
            } else if (destination != null && !Files.exists(destination)) {
                // Every chunk is already marked received in storage, but nothing has actually
                // been written to disk yet -- true only when accept-time found zero missing
                // chunks with no prior write ever having happened (a pathological "already fully
                // resumed, output file never created" edge case). Create an empty placeholder so
                // sha256HexOfFile below has something to hash rather than throwing.
                Files.createFile(destination);
                hashSource = destination;
            } else {
                hashSource = destination;
            }

            String actualHash = hashSource != null ? FileChunker.sha256HexOfFile(hashSource) : "";
            boolean hashMatches = actualHash.equals(transfer.fileHash);
            if (partFile != null && Files.exists(partFile)) {
                if (hashMatches && destination != null) {
                    Files.move(partFile, destination, StandardCopyOption.REPLACE_EXISTING);
                } else if (!hashMatches) {
                    Files.deleteIfExists(partFile);
                }
            }
            TransferState finalState = hashMatches ? TransferState.COMPLETED : TransferState.FAILED;
            storage.updateTransferState(transferId, finalState);
            verified = hashMatches;

            log.info("transfer {} complete: {} - {}", transferId, destination,
                    hashMatches ? "hash verified" : "HASH MISMATCH, marked FAILED");
            eventListener.onFileTransferProgress(transferId, transfer.totalChunks, transfer.totalChunks, finalState);
        } catch (Exception e) {
            log.warn("FAILED to finalize transfer {}", transferId, e);
            storage.updateTransferState(transferId, TransferState.FAILED);
            eventListener.onFileTransferProgress(transferId, transfer.totalChunks, transfer.totalChunks, TransferState.FAILED);
        } finally {
            synchronized (transfer) {
                closeStagingHandle(transfer);
            }
            // Evict completed transfer from in-memory map to prevent unbounded memory growth.
            // Historical record remains in storage (file_transfers table).
            incomingTransfers.remove(transferId);
        }
        if (verified) {
            sendCompletionConfirmation(transferId, transfer.senderPeerId, transfer.senderAddress);
        }
    }

    public int activeOutgoingTransferCount() {
        return outgoingTransfers.size();
    }

    public int activeIncomingTransferCount() {
        return incomingTransfers.size();
    }

    @Override
    public void close() {
        for (IncomingTransfer transfer : incomingTransfers.values()) {
            synchronized (transfer) {
                closeStagingHandle(transfer);
            }
        }
    }

    private static Path stagingPathFor(Path destination) {
        if (destination == null) {
            return null;
        }
        Path fileName = destination.getFileName();
        String partName = (fileName != null ? fileName.toString() : "transfer") + ".part";
        return destination.resolveSibling(partName);
    }

    private static void writeChunkToStaging(IncomingTransfer transfer, int chunkIndex, byte[] plaintext) throws IOException {
        IOException lastFailure = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                synchronized (transfer) {
                    if (transfer.stagingHandle == null) {
                        Path target = transfer.stagingFile != null ? transfer.stagingFile : transfer.outputFile;
                        if (target == null) {
                            throw new IOException("No destination path configured for transfer");
                        }
                        if (target.getParent() != null) {
                            Files.createDirectories(target.getParent());
                        }
                        transfer.stagingHandle = new RandomAccessFile(target.toFile(), "rw");
                    }
                    transfer.stagingHandle.seek((long) chunkIndex * transfer.chunkSize);
                    transfer.stagingHandle.write(plaintext);
                    return;
                }
            } catch (IOException e) {
                lastFailure = e;
                synchronized (transfer) {
                    closeStagingHandle(transfer);
                }
                if (attempt < 2) {
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw lastFailure;
    }

    private static void closeStagingHandle(IncomingTransfer transfer) {
        RandomAccessFile handle = transfer.stagingHandle;
        transfer.stagingHandle = null;
        if (handle != null) {
            try {
                handle.close();
            } catch (IOException e) {
                log.warn("failed to close staging handle: {}", e.getMessage());
            }
        }
    }

    /** What this node needs to answer a chunk request for a transfer it initiated via {@code sendFile}. */
    private static final class OutgoingTransfer {
        final Path sourceFile;
        final FileKey fileKey;
        final String fileHash;
        final int chunkSize;
        final int totalChunks; // computed from the real source file's size -- see registerOutgoingTransfer
        final PeerId targetPeerId;
        final String targetDirectMultiaddr;
        final String targetRelayMultiaddr;
        final long createdAtEpochMs;
        volatile long lastActivityEpochMs;
        volatile boolean cancelled;
        volatile boolean confirmed;
        boolean restored;
        boolean mayAwaitConfirmation;
        int nudges;
        long lastNudgeEpochMs;
        final Set<Integer> sentChunkIndices = Collections.synchronizedSet(new HashSet<>());

        OutgoingTransfer(Path sourceFile, FileKey fileKey, String fileHash, int chunkSize, int totalChunks,
                          PeerId targetPeerId, String targetDirectMultiaddr, String targetRelayMultiaddr) {
            this.sourceFile = sourceFile;
            this.fileKey = fileKey;
            this.fileHash = fileHash;
            this.chunkSize = chunkSize;
            this.totalChunks = totalChunks;
            this.targetPeerId = targetPeerId;
            this.targetDirectMultiaddr = targetDirectMultiaddr;
            this.targetRelayMultiaddr = targetRelayMultiaddr;
            this.createdAtEpochMs = System.currentTimeMillis();
            this.lastActivityEpochMs = this.createdAtEpochMs;
        }
    }

    /** What this node needs to receive (or decide whether to accept) a transfer offered to it. */
    private static final class IncomingTransfer {
        final PeerId senderPeerId;
        final String senderAddress;
        final String fileName;
        final String fileHash;
        final int totalChunks;
        final int chunkSize;
        final FileKey fileKey;
        final long offeredAtEpochMs;
        volatile long lastActivityEpochMs;
        boolean paused; // guarded by synchronized(this)
        volatile boolean cancelled;
        volatile Path outputFile; // null until acceptFileTransfer is called
        volatile Path stagingFile; // .part sibling used during transfer so sync/AV tools do not lock final destination
        RandomAccessFile stagingHandle; // guarded by synchronized(this)
        final Deque<Integer> pendingRequestQueue = new ArrayDeque<>();
        final Set<Integer> activeWindow = new HashSet<>();
        boolean dispatchingWindow;
        long lastWindowRequestEpochMs;
        int windowRetryAttempts;

        IncomingTransfer(PeerId senderPeerId, String senderAddress, String fileName, String fileHash,
                          int totalChunks, int chunkSize, FileKey fileKey) {
            this(senderPeerId, senderAddress, fileName, fileHash, totalChunks, chunkSize, fileKey,
                    System.currentTimeMillis());
        }

        IncomingTransfer(PeerId senderPeerId, String senderAddress, String fileName, String fileHash,
                          int totalChunks, int chunkSize, FileKey fileKey, long offeredAtEpochMs) {
            this.offeredAtEpochMs = offeredAtEpochMs;
            this.lastActivityEpochMs = offeredAtEpochMs;
            this.senderPeerId = senderPeerId;
            this.senderAddress = senderAddress;
            this.fileName = fileName;
            this.fileHash = fileHash;
            this.totalChunks = totalChunks;
            this.chunkSize = chunkSize;
            this.fileKey = fileKey;
        }
    }
}
