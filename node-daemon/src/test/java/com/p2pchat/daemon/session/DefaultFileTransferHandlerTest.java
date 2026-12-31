package com.p2pchat.daemon.session;

import com.p2pchat.filetransfer.ChunkCipher;
import com.p2pchat.filetransfer.FileChunker;
import com.p2pchat.filetransfer.FileKey;
import com.p2pchat.filetransfer.wire.FileChunkPayload;
import com.p2pchat.filetransfer.wire.FileChunkRequestPayload;
import com.p2pchat.filetransfer.wire.FileOfferPayload;
import com.p2pchat.filetransfer.wire.FileTransferMessage;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.ConnectivityStatus;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.TransferState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end tests for {@link DefaultFileTransferHandler} — two fully independent instances
 * (separate {@link StorageService}, separate temp directories, simulating two separate daemons)
 * wired together by a fake transport in place of real network/crypto. The transport is fake; the
 * chunking, AES-256-GCM encryption/decryption, disk writes, and SHA-256 whole-file hash
 * verification are all completely real — this proves the actual state machine, not a mock of it.
 */
class DefaultFileTransferHandlerTest {

    private SqliteDatabase senderDb;
    private SqliteDatabase receiverDb;

    @AfterEach
    void tearDown() throws SQLException {
        if (senderDb != null) senderDb.close();
        if (receiverDb != null) receiverDb.close();
    }

    @Test
    void happyPathSingleChunkRoundTripsExactBytesAndFiresEvents(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500);
        Path saveFile = h.receiverDir.resolve("received.bin");

        List<Harness.CapturedEvent> events = new CopyOnWriteArrayList<>();
        h.receiverListener = h.captureInto(events);

        String transferId = h.offer(sourceFile);
        assertThat(h.receiverStorage.missingChunks(transferId, 1)).containsExactly(0);
        assertThat(events).anyMatch(e -> e.type().equals("offer"));

        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        assertThat(h.receiverStorage.missingChunks(transferId, 1)).isEmpty();
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
        assertThat(events).anyMatch(e -> e.type().equals("progress") && e.state() == TransferState.COMPLETED);
    }

    @Test
    void multiChunkFileWithShortLastChunkReassemblesExactly(@TempDir Path tempDir) throws Exception {
        // chunkSize is FileChunker.MIN_CHUNK_SIZE_BYTES, not an arbitrarily tiny test value -- see
        // pre-m6h-hardening-plan.md finding C-3: DefaultFileTransferHandler now rejects any offer
        // below that bound, so this (and the other Harness(tempDir, 10) tests below) moved up from
        // a tiny hardcoded chunk size to the real minimum, scaling file sizes to preserve each
        // test's actual point (here: multiple chunks, with a genuinely short last one) rather than
        // just its literal old numbers.
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("bigger.bin", 3209); // 3 full 1024-byte chunks + a 137-byte short one
        Path saveFile = h.receiverDir.resolve("received.bin");

        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        int totalChunks = FileChunker.chunkCount(3209, 1024);
        assertThat(totalChunks).isEqualTo(4); // 3 full chunks + 1 short one (137 bytes)
        assertThat(h.receiverStorage.missingChunks(transferId, totalChunks)).isEmpty();
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
    }

    @Test
    void theAcceptGateGenuinelyBlocksChunkRequestsUntilAccepted(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("gated.bin", 100);
        Path saveFile = h.receiverDir.resolve("received.bin");

        AtomicInteger chunkRequestsSeenBySender = new AtomicInteger(0);
        h.onSenderChunkRequestObserved = req -> chunkRequestsSeenBySender.incrementAndGet();

        String transferId = h.offer(sourceFile);
        assertThat(chunkRequestsSeenBySender).hasValue(0);
        assertThat(h.receiverStorage.missingChunks(transferId, 1)).containsExactly(0); // nothing received yet

        h.receiverHandler.acceptFileTransfer(transferId, saveFile);
        assertThat(chunkRequestsSeenBySender).hasValue(1);
    }

    @Test
    void resumeAfterSimulatedRestartRequestsOnlyGenuinelyMissingChunks(@TempDir Path tempDir) throws Exception {
        // See multiChunkFileWithShortLastChunkReassemblesExactly's comment on why this moved from
        // chunkSize=10 to FileChunker.MIN_CHUNK_SIZE_BYTES. 6144 = 6 * 1024 -- an exact multiple,
        // deliberately (this test is about resume/restart behavior by chunk index, not about
        // short-last-chunk handling, which the other test already covers).
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("resumable.bin", 6144); // 6 chunks: indices 0..5
        Path saveFile = h.receiverDir.resolve("received.bin");

        // First attempt: simulate an interruption where only the first 3 chunks (0, 1, 2) arrive before crash
        h.senderChunkFilter = chunk -> chunk.chunkIndex() < 3;
        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        // Chunks 0, 1, 2 received; chunks 3, 4, 5 still missing; transfer state is IN_PROGRESS
        assertThat(h.receiverStorage.missingChunks(transferId, 6)).containsExactly(3, 4, 5);
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.IN_PROGRESS);

        // Simulate a restart: a brand new DefaultFileTransferHandler (fresh in-memory maps), same
        // StorageService (file_chunk_state genuinely persisted)
        AtomicInteger chunksRequestedOnResume = new AtomicInteger(0);
        h.onSenderChunkRequestObserved = req -> chunksRequestedOnResume.addAndGet(req.missingChunkIndices().length);
        h.rebuildReceiverHandlerSimulatingRestart();
        h.senderChunkFilter = chunk -> true; // now allow all chunks through

        // Nothing is re-offered: the app never does that. The restored handler asks by itself.
        h.receiverHandler.retryStalledIncomingWindows(1, 4);

        assertThat(chunksRequestedOnResume).hasValue(3); // only chunks 3, 4, 5 were requested
        assertThat(h.receiverStorage.missingChunks(transferId, 6)).isEmpty();
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
    }

    @Test
    void aTransferFinishesAfterTheSenderRestarts(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("sender-restart.bin", 6144);
        Path saveFile = h.receiverDir.resolve("received.bin");
        h.senderChunkFilter = chunk -> chunk.chunkIndex() < 3;
        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        h.rebuildSenderHandlerSimulatingRestart();
        h.senderChunkFilter = chunk -> true;
        Thread.sleep(5);
        h.receiverHandler.retryStalledIncomingWindows(1, 4);

        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(h.senderStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
    }

    @Test
    void anUnansweredOfferCanStillBeAcceptedAfterTheReceiverRestarts(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("later.bin", 3000);
        Path saveFile = h.receiverDir.resolve("received.bin");
        String transferId = h.offer(sourceFile);

        h.rebuildReceiverHandlerSimulatingRestart();
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
    }

    @Test
    void theSenderIsNotCompletedWhileTheReceiverIsStillMissingAChunk(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("one-lost.bin", 4096);
        h.senderChunkFilter = chunk -> chunk.chunkIndex() != 2;
        String transferId = h.offer(sourceFile);

        h.receiverHandler.acceptFileTransfer(transferId, h.receiverDir.resolve("received.bin"));

        assertThat(h.senderStorage.getTransferState(transferId)).isEqualTo(TransferState.IN_PROGRESS);
        h.receiverHandler.close();
        h.senderHandler.close();
    }

    @Test
    void aLostConfirmationIsRecoveredByNudgingTheReceiver(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("lost-confirmation.bin", 3000);
        h.dropConfirmations = true;
        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, h.receiverDir.resolve("received.bin"));
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(h.senderStorage.getTransferState(transferId)).isEqualTo(TransferState.IN_PROGRESS);

        h.dropConfirmations = false;
        h.rebuildSenderHandlerSimulatingRestart(); // the harder case: the sender has forgotten what it sent
        Thread.sleep(5);
        h.senderHandler.nudgeUnconfirmedOutgoing(1);

        assertThat(h.senderStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(h.senderHandler.activeOutgoingTransferCount()).isZero();
    }

    @Test
    void aSilentSenderPausesTheDownloadAndItContinuesWhenTheSenderReturns(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("paused.bin", 4096);
        Path saveFile = h.receiverDir.resolve("received.bin");
        h.senderChunkFilter = chunk -> false;
        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);
        h.receiverHandler.setPausedRetryInterval(Duration.ofMillis(1));

        for (int i = 0; i < 4; i++) {
            Thread.sleep(5);
            h.receiverHandler.retryStalledIncomingWindows(1, 2);
        }
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.PAUSED);

        h.senderChunkFilter = chunk -> true;
        Thread.sleep(5);
        h.receiverHandler.retryStalledIncomingWindows(1, 2);

        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
    }

    @Test
    void chunksReceivedOutOfOrderSurviveBothSidesRestarting(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("gaps.bin", 6144);
        Path saveFile = h.receiverDir.resolve("received.bin");
        h.senderChunkFilter = chunk -> chunk.chunkIndex() == 0 || chunk.chunkIndex() == 4;
        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        h.rebuildSenderHandlerSimulatingRestart();
        h.rebuildReceiverHandlerSimulatingRestart();
        h.senderChunkFilter = chunk -> true;
        h.receiverHandler.retryStalledIncomingWindows(1, 4);

        assertThat(h.senderStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
    }

    @Test
    void anOfferThatCouldNotBeSentIsFailedAndNeverResumed(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        String transferId = h.offer(h.writeRandomFile("unsent.bin", 3000));

        h.senderHandler.abandonOutgoingTransfer(transferId);

        assertThat(h.senderStorage.getTransferState(transferId)).isEqualTo(TransferState.FAILED);
        assertThat(h.senderStorage.resumableTransfers()).isEmpty();
        assertThat(h.senderHandler.activeOutgoingTransferCount()).isZero();
    }

    @Test
    void aWholeFileHashMismatchIsMarkedFailedNotSilentlyAccepted(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("original.bin", 200);
        Path saveFile = h.receiverDir.resolve("received.bin");

        List<Harness.CapturedEvent> events = new CopyOnWriteArrayList<>();
        h.receiverListener = h.captureInto(events);
        h.nextOfferFileHashOverride = "0".repeat(64); // deliberately wrong

        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        assertThat(events).anyMatch(e -> e.type().equals("progress") && e.state() == TransferState.FAILED);
    }

    @Test
    void duplicateOfferAfterAcceptDoesNotResetOrCorruptAnAlreadyCompletedTransfer(@TempDir Path tempDir) throws Exception {
        // See multiChunkFileWithShortLastChunkReassemblesExactly's comment on why this moved from
        // chunkSize=10. This test's point is offer-deduplication after accept, not chunk count, so
        // a single chunk (55 bytes < 1024) is fine here.
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("retry.bin", 55);
        Path saveFile = h.receiverDir.resolve("received.bin");

        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));

        h.reOffer(transferId, sourceFile); // sender retries its own offer send
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile)); // untouched
    }

    @Test
    void outgoingTransfersAreEvictedAfterTtlExpires(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500);

        DefaultFileTransferHandler shortTtlHandler = new DefaultFileTransferHandler(
                h.senderStorage, DaemonEventListener.NONE, Duration.ofMillis(50));

        FileKey key1 = FileKey.generate();
        shortTtlHandler.registerOutgoingTransfer("t1", sourceFile, key1, 1024, h.receiverId, null, null);

        // Wait for TTL to expire
        Thread.sleep(80);

        // Registering a new transfer triggers eviction of t1
        FileKey key2 = FileKey.generate();
        shortTtlHandler.registerOutgoingTransfer("t2", sourceFile, key2, 1024, h.receiverId, null, null);

        // An incoming chunk request for t1 should now be rejected as unknown/expired
        AtomicInteger chunksServed = new AtomicInteger(0);
        shortTtlHandler.attach((target, direct, relay, msg) -> {
            chunksServed.incrementAndGet();
            return CompletableFuture.completedFuture(ConnectivityStatus.DIRECT);
        }, h.senderId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value());

        shortTtlHandler.onFileChunkRequest(h.receiverId, new FileChunkRequestPayload("t1", new int[]{0}));
        assertThat(chunksServed).hasValue(0); // t1 was evicted

        // But t2 is still active
        shortTtlHandler.onFileChunkRequest(h.receiverId, new FileChunkRequestPayload("t2", new int[]{0}));
        assertThat(chunksServed).hasValue(1); // t2 served
    }

    @Test
    void duplicateOfferForAlreadyCompletedTransferIsIgnoredQuietly(@TempDir Path tempDir) throws Exception {
        // See multiChunkFileWithShortLastChunkReassemblesExactly's comment on why this moved from
        // chunkSize=10. This test's point is duplicate-offer suppression after completion, not
        // chunk count, so a single chunk (30 bytes < 1024) is fine here.
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("completed.bin", 30);
        Path saveFile = h.receiverDir.resolve("received.bin");

        AtomicInteger offerEvents = new AtomicInteger(0);
        h.receiverListener = new DaemonEventListener() {
            @Override
            public void onFileOfferReceived(String transferId, PeerId sender, String fileName, long fileSize) {
                offerEvents.incrementAndGet();
            }
        };

        String transferId = h.offer(sourceFile);
        assertThat(offerEvents).hasValue(1);

        h.receiverHandler.acceptFileTransfer(transferId, saveFile);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);

        // Receiver daemon restarts (clearing in-memory maps)
        h.rebuildReceiverHandlerSimulatingRestart();

        // Sender re-offers the already-completed transfer
        h.reOffer(transferId, sourceFile);

        // Event listener should NOT be notified again, and transfer state remains COMPLETED
        assertThat(offerEvents).hasValue(1);
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
    }

    @Test
    void failedTransferCanBeRetriedOnReOfferAndSucceeds(@TempDir Path tempDir) throws Exception {
        // See multiChunkFileWithShortLastChunkReassemblesExactly's comment on why this moved from
        // chunkSize=10. 5120 = 5 * 1024 -- an exact multiple, preserving the original "5 chunks"
        // this test's assertions depend on.
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("retry-fail.bin", 5120);
        Path saveFile = h.receiverDir.resolve("received.bin");

        // First attempt: override expected file hash so whole-file SHA-256 validation fails
        h.nextOfferFileHashOverride = "0000000000000000000000000000000000000000000000000000000000000000";
        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.FAILED);
        assertThat(h.receiverStorage.missingChunks(transferId, 5)).isEmpty(); // all chunks were received before hash check

        // Second attempt (retry): sender re-offers with correct hash
        h.reOffer(transferId, sourceFile);

        // State is reset to OFFERED and chunk state is cleared
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.OFFERED);
        assertThat(h.receiverStorage.missingChunks(transferId, 5)).containsExactly(0, 1, 2, 3, 4);

        // Receiver accepts retry
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        // Should complete successfully with matching file content and COMPLETED state
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
    }

    // ---------------------------------------------------------------------------------------
    // pre-m6h-hardening-plan.md finding C-3. Everything below exercises validation that didn't
    // exist before this fix: FileOfferPayload is entirely wire-supplied, so these construct
    // offers directly (bypassing Harness.offer()'s auto-computed-valid values) the way a
    // malicious or simply buggy peer's payload would arrive.

    @Test
    void offerWithChunkSizeBelowMinimumIsRejectedWithoutCreatingAnyState(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500);
        List<Harness.CapturedEvent> events = new CopyOnWriteArrayList<>();
        h.receiverListener = h.captureInto(events);

        String transferId = UUID.randomUUID().toString();
        int belowMinimum = FileChunker.MIN_CHUNK_SIZE_BYTES - 1;
        FileOfferPayload badOffer = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                "source.bin", 500, FileChunker.sha256HexOfFile(sourceFile), belowMinimum,
                FileChunker.chunkCount(500, belowMinimum), FileKey.generate().bytes());

        h.receiverHandler.onFileOffer(h.senderId, badOffer);

        assertThat(h.receiverStorage.getTransferState(transferId)).isNull(); // never persisted
        assertThat(events).isEmpty(); // onFileOfferReceived never fired
    }

    @Test
    void offerWithChunkSizeAboveMaximumIsRejected(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500);

        String transferId = UUID.randomUUID().toString();
        int aboveMaximum = FileChunker.MAX_CHUNK_SIZE_BYTES + 1;
        FileOfferPayload badOffer = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                "source.bin", 500, FileChunker.sha256HexOfFile(sourceFile), aboveMaximum, 1, FileKey.generate().bytes());

        h.receiverHandler.onFileOffer(h.senderId, badOffer);

        assertThat(h.receiverStorage.getTransferState(transferId)).isNull();
    }

    @Test
    void offerWithZeroOrNegativeTotalChunksIsRejected(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500);

        for (int badTotalChunks : new int[] {0, -1, -1000}) {
            String transferId = UUID.randomUUID().toString();
            FileOfferPayload badOffer = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                    "source.bin", 500, FileChunker.sha256HexOfFile(sourceFile), 1024, badTotalChunks, FileKey.generate().bytes());

            h.receiverHandler.onFileOffer(h.senderId, badOffer);

            assertThat(h.receiverStorage.getTransferState(transferId))
                    .as("totalChunks=%d should have been rejected", badTotalChunks).isNull();
        }
    }

    // ---- F-13a (pre-m6h-hardening-plan.md): a zero-byte file is a valid file ----

    @Test
    void aZeroByteFileTransfersEndToEndAndVerifiesTheEmptyHash(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("empty.bin", 0);
        Path saveFile = h.receiverDir.resolve("received-empty.bin");
        List<Harness.CapturedEvent> events = new CopyOnWriteArrayList<>();
        h.receiverListener = h.captureInto(events);

        String transferId = h.offer(sourceFile);

        // Before the fix the receiver silently dropped this offer: validateOffer rejected
        // totalChunks <= 0, while the sender had already reported success.
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.OFFERED);
        assertThat(events).anyMatch(e -> e.type().equals("offer"));

        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        assertThat(Files.exists(saveFile)).isTrue();
        assertThat(Files.size(saveFile)).isZero();
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(events).anyMatch(e -> e.type().equals("progress") && e.state() == TransferState.COMPLETED);
    }

    @Test
    void acceptingAZeroByteFileReplacesAnExistingDestinationRatherThanFailingOnItsHash(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("empty.bin", 0);
        Path saveFile = h.receiverDir.resolve("already-here.bin");
        Files.write(saveFile, "old content the user chose to overwrite".getBytes());

        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        // Same contract as a non-empty transfer: accepting means the received content becomes the
        // destination's content. Otherwise the old bytes would be hashed and the transfer FAILED.
        assertThat(Files.size(saveFile)).isZero();
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
    }

    @Test
    void aZeroByteFileOfferWithNonZeroTotalChunksIsStillRejected(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        String transferId = UUID.randomUUID().toString();
        FileOfferPayload inconsistent = new FileOfferPayload(transferId,
                "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(), "empty.bin", 0,
                FileChunker.sha256Hex(new byte[0]), 1024, 5, FileKey.generate().bytes());

        h.receiverHandler.onFileOffer(h.senderId, inconsistent);

        assertThat(h.receiverStorage.getTransferState(transferId)).isNull();
    }

    @Test
    void aNonEmptyFileClaimingZeroChunksIsStillRejected(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        String transferId = UUID.randomUUID().toString();
        FileOfferPayload inconsistent = new FileOfferPayload(transferId,
                "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(), "x.bin", 1,
                "0".repeat(64), 1024, 0, FileKey.generate().bytes());

        h.receiverHandler.onFileOffer(h.senderId, inconsistent);

        assertThat(h.receiverStorage.getTransferState(transferId)).isNull();
    }

    // ---- F-13f (pre-m6h-hardening-plan.md): chunk traffic must come from the transfer's own peer.
    // Authenticated encryption already makes a forged chunk fail, so this is defence in depth:
    // one `if` and a log line each, so a transferId alone never lets a third party interact.

    @Test
    void aChunkRequestFromAPeerOtherThanTheTransfersReceiverIsIgnored(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("guarded.bin", 100);
        AtomicInteger chunksSent = new AtomicInteger(0);
        h.senderChunkFilter = chunk -> {
            chunksSent.incrementAndGet();
            return true;
        };
        String transferId = h.offer(sourceFile);
        PeerId stranger = new PeerId("12D3KooWStranger3333333333333333333333333333333333");

        h.senderHandler.onFileChunkRequest(stranger, new FileChunkRequestPayload(transferId, new int[] {0}));
        assertThat(chunksSent.get()).as("a stranger who knows the transferId must get nothing").isZero();

        // Positive control: the same request from the real receiver is served.
        h.senderHandler.onFileChunkRequest(h.receiverId, new FileChunkRequestPayload(transferId, new int[] {0}));
        assertThat(chunksSent.get()).isEqualTo(1);
    }

    @Test
    void aChunkFromAPeerOtherThanTheOffersSenderIsIgnored(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("guarded2.bin", 100);
        Path saveFile = h.receiverDir.resolve("received.bin");
        List<FileChunkPayload> captured = new CopyOnWriteArrayList<>();
        h.senderChunkFilter = chunk -> {
            captured.add(chunk); // hold it back instead of delivering, so the test controls who "sends" it
            return false;
        };
        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);
        assertThat(captured).hasSize(1);
        PeerId stranger = new PeerId("12D3KooWStranger3333333333333333333333333333333333");

        h.receiverHandler.onFileChunk(stranger, captured.get(0));
        assertThat(h.receiverStorage.missingChunks(transferId, 1)).as("still missing: ignored").containsExactly(0);

        // Positive control: the very same chunk from the real sender is accepted and completes the file.
        h.receiverHandler.onFileChunk(h.senderId, captured.get(0));
        assertThat(h.receiverStorage.missingChunks(transferId, 1)).isEmpty();
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
    }

    // ---- F-6 (pre-m6h-hardening-plan.md): the chunk request is sent to an address the OFFERING
    // peer wrote into its offer. It must pass the dial policy; a refused address falls back to the
    // relay (direct = null) rather than failing the transfer.

    private static DialPolicy lanOnlyPolicy() throws Exception {
        DialPolicy.Subnet lan = new DialPolicy.Subnet(java.net.InetAddress.getByName("192.168.1.20"), 24);
        return DialPolicy.strict(() -> List.of(lan), false);
    }

    @Test
    void aChunkRequestIsNeverDialedToAPeerSuppliedLoopbackAddressAndFallsBackToRelay(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setDialPolicy(lanOnlyPolicy());
        Path sourceFile = h.writeRandomFile("f.bin", 100);
        Path saveFile = h.receiverDir.resolve("received.bin");

        // A hostile offer: "send your chunk request to my loopback port 22" -- here, the receiver's own.
        String transferId = h.offerClaimingSenderAddress(sourceFile, "/ip4/127.0.0.1/tcp/22/p2p/" + h.senderId.value());
        h.receiverDirectAddresses.clear();
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        // The request was still sent -- the transfer is not failed -- but with NO direct address.
        assertThat(h.receiverDirectAddresses).as("no outbound dial: relay only")
                .containsExactly((String) null, (String) null); // chunk request, then confirmation
        // ...and the transfer still completed over that fallback path.
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
    }

    @Test
    void aChunkRequestIsNotDialedToAnAddressNamingADifferentPeerOrAnUnattachedPrivateSubnet(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setDialPolicy(lanOnlyPolicy());
        Path sourceFile = h.writeRandomFile("f.bin", 100);

        for (String hostile : List.of(
                "/ip4/192.168.1.50/tcp/9000/p2p/12D3KooWSomeoneElse",     // right subnet, wrong identity
                "/ip4/10.20.30.40/tcp/9000/p2p/" + h.senderId.value(),    // private, not an attached subnet
                "/dns4/localhost/tcp/22/p2p/" + h.senderId.value())) {    // DNS is refused outright
            String transferId = h.offerClaimingSenderAddress(sourceFile, hostile);
            h.receiverDirectAddresses.clear();
            h.receiverHandler.acceptFileTransfer(transferId, h.receiverDir.resolve(UUID.randomUUID() + ".bin"));
            assertThat(h.receiverDirectAddresses).as(hostile).containsExactly((String) null, (String) null);
        }
    }

    @Test
    void aChunkRequestIsStillDialedDirectlyToALegitimateLanAddress(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setDialPolicy(lanOnlyPolicy());
        Path sourceFile = h.writeRandomFile("f.bin", 100);
        String lanAddress = "/ip4/192.168.1.50/tcp/9000/p2p/" + h.senderId.value();

        String transferId = h.offerClaimingSenderAddress(sourceFile, lanAddress);
        h.receiverDirectAddresses.clear();
        h.receiverHandler.acceptFileTransfer(transferId, h.receiverDir.resolve("received.bin"));

        assertThat(h.receiverDirectAddresses).containsExactly(lanAddress, lanAddress); // positive control: LAN chat keeps working
    }

    // ---- F-7d (pre-m6h-hardening-plan.md): pending offers are bounded and expire. onFileOffer persists a
    // row and a map entry per offer BEFORE the user accepts, so without a cap anyone able to message
    // this node could grow both without limit.

    private static FileOfferPayload offerFrom(PeerId peer, String transferId) {
        return new FileOfferPayload(transferId, "/ip4/10.0.0.9/tcp/9000/p2p/" + peer.value(), "f.bin", 100,
                "0".repeat(64), 1024, 1, FileKey.generate().bytes());
    }

    private static String id(int n) {
        return String.format("b2b2b2b2-0000-4000-8000-%012d", n);
    }

    private static DefaultFileTransferHandler.PendingOfferLimits limits(long ttlMillis, int perSender, int total) {
        return new DefaultFileTransferHandler.PendingOfferLimits(Duration.ofMillis(ttlMillis), perSender, total);
    }

    @Test
    void aSingleSenderIsCutOffAtThePerSenderPendingOfferCap(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setPendingOfferLimits(limits(86_400_000, 3, 100));
        List<Harness.CapturedEvent> events = new CopyOnWriteArrayList<>();
        h.receiverListener = h.captureInto(events);

        for (int i = 1; i <= 5; i++) {
            h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(i)));
        }

        assertThat(h.receiverStorage.getTransferState(id(3))).isEqualTo(TransferState.OFFERED);
        assertThat(h.receiverStorage.getTransferState(id(4))).as("beyond the cap: no row").isNull();
        assertThat(h.receiverStorage.getTransferState(id(5))).isNull();
        assertThat(events.stream().filter(e -> e.type().equals("offer")).count()).as("no event for dropped offers").isEqualTo(3);
    }

    @Test
    void theGlobalCapStopsManySendersEachWellUnderTheirOwnQuota(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setPendingOfferLimits(limits(86_400_000, 5, 4));

        for (int i = 1; i <= 6; i++) {
            PeerId stranger = new PeerId("12D3KooWStranger" + i);
            h.receiverHandler.onFileOffer(stranger, offerFrom(stranger, id(i)));
        }

        assertThat(h.receiverStorage.getTransferState(id(4))).isEqualTo(TransferState.OFFERED);
        assertThat(h.receiverStorage.getTransferState(id(5))).isNull();
        assertThat(h.receiverStorage.getTransferState(id(6))).isNull();
    }

    @Test
    void anAcceptedOfferNoLongerCountsAsPending(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setPendingOfferLimits(limits(86_400_000, 1, 100));

        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(1)));
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(2)));
        assertThat(h.receiverStorage.getTransferState(id(2))).as("cap of 1 reached").isNull();

        h.receiverHandler.acceptFileTransfer(id(1), h.receiverDir.resolve("a.bin"));
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(3)));

        assertThat(h.receiverStorage.getTransferState(id(3))).as("room again once #1 was accepted").isEqualTo(TransferState.OFFERED);
    }

    @Test
    void aRepeatedOfferForTheSamePendingTransferIsARefreshNotASecondCountedOffer(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setPendingOfferLimits(limits(86_400_000, 2, 100));

        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(1)));
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(1))); // sender retry
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(2)));

        assertThat(h.receiverStorage.getTransferState(id(2))).as("the retry used no extra slot").isEqualTo(TransferState.OFFERED);
    }

    @Test
    void unacceptedOffersExpireLeaveNoEntryAreMarkedCancelledAndAnnounced(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setPendingOfferLimits(limits(30, 10, 100));
        List<Harness.CapturedEvent> events = new CopyOnWriteArrayList<>();
        h.receiverListener = h.captureInto(events);
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(1)));

        Thread.sleep(80);
        int expired = h.receiverHandler.expirePendingOffers();

        assertThat(expired).isEqualTo(1);
        assertThat(h.receiverStorage.getTransferState(id(1))).isEqualTo(TransferState.CANCELLED);
        assertThat(events).anyMatch(e -> e.type().equals("progress") && e.state() == TransferState.CANCELLED);
        // "No map entry": accepting it now is the same as accepting an unknown offer -- nothing is sent.
        h.receiverDirectAddresses.clear();
        h.receiverHandler.acceptFileTransfer(id(1), h.receiverDir.resolve("late.bin"));
        assertThat(h.receiverDirectAddresses).isEmpty();
        assertThat(h.receiverHandler.expirePendingOffers()).as("idempotent").isZero();
    }

    @Test
    void acceptingAnOfferThatHasPassedItsTtlIsIgnoredEvenIfNoSweepHasRun(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setPendingOfferLimits(limits(30, 10, 100));
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(1)));

        Thread.sleep(80);
        h.receiverDirectAddresses.clear();
        h.receiverHandler.acceptFileTransfer(id(1), h.receiverDir.resolve("late.bin"));

        // The sender evicts its own outgoing transfer at the same TTL, so accepting past it could only strand the transfer.
        assertThat(h.receiverDirectAddresses).isEmpty();
        assertThat(h.receiverStorage.getTransferState(id(1))).isEqualTo(TransferState.CANCELLED);
    }

    @Test
    void anArrivingOfferSweepsExpiredOnesFirstSoTheyDoNotHoldACapSlot(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setPendingOfferLimits(limits(30, 1, 100));
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(1)));

        Thread.sleep(80);
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(2)));

        assertThat(h.receiverStorage.getTransferState(id(1))).isEqualTo(TransferState.CANCELLED);
        assertThat(h.receiverStorage.getTransferState(id(2))).isEqualTo(TransferState.OFFERED);
    }

    @Test
    void anAcceptedTransferIsNeverExpired(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.setPendingOfferLimits(limits(30, 10, 100));
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(1)));
        h.receiverHandler.acceptFileTransfer(id(1), h.receiverDir.resolve("a.bin"));

        Thread.sleep(80);

        assertThat(h.receiverHandler.expirePendingOffers()).isZero();
        assertThat(h.receiverStorage.getTransferState(id(1))).isNotEqualTo(TransferState.CANCELLED);
    }

    @Test
    void aReOfferOfAPendingTransferIdFromADifferentPeerCannotTakeItOver(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.receiverHandler.onFileOffer(h.senderId, offerFrom(h.senderId, id(1)));
        PeerId mallory = new PeerId("12D3KooWMallory");

        h.receiverHandler.onFileOffer(mallory, offerFrom(mallory, id(1)));   // same transferId, different peer
        h.receiverTargets.clear();
        h.receiverHandler.acceptFileTransfer(id(1), h.receiverDir.resolve("a.bin"));

        // The chunk request still goes to the peer that really made the offer, not to Mallory.
        assertThat(h.receiverTargets).containsExactly(h.senderId);
    }

    @Test
    void theDefaultPendingOfferLimitsAreTwentyPerSenderTwoHundredTotalAndTheOutgoingTtl() {
        assertThat(DefaultFileTransferHandler.PendingOfferLimits.DEFAULT.maxPerSender()).isEqualTo(20);
        assertThat(DefaultFileTransferHandler.PendingOfferLimits.DEFAULT.maxTotal()).isEqualTo(200);
        assertThat(DefaultFileTransferHandler.PendingOfferLimits.DEFAULT.ttl())
                .isEqualTo(DefaultFileTransferHandler.DEFAULT_OUTGOING_TRANSFER_TTL);
    }

    // ---- F-3c: the chunk-size ceiling

    @Test
    void anOfferAtTheMaximumChunkSizeIsAcceptedAndOneByteOverIsRejected(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        FileOfferPayload atMax = new FileOfferPayload(id(1), "/ip4/10.0.0.9/tcp/9000/p2p/" + h.senderId.value(), "f.bin",
                100, "0".repeat(64), FileChunker.MAX_CHUNK_SIZE_BYTES, 1, FileKey.generate().bytes());
        FileOfferPayload overMax = new FileOfferPayload(id(2), "/ip4/10.0.0.9/tcp/9000/p2p/" + h.senderId.value(), "f.bin",
                100, "0".repeat(64), FileChunker.MAX_CHUNK_SIZE_BYTES + 1, 1, FileKey.generate().bytes());

        h.receiverHandler.onFileOffer(h.senderId, atMax);
        h.receiverHandler.onFileOffer(h.senderId, overMax);

        assertThat(h.receiverStorage.getTransferState(id(1))).isEqualTo(TransferState.OFFERED);
        assertThat(h.receiverStorage.getTransferState(id(2))).isNull();
    }

    @Test
    void offerWithNegativeFileSizeIsRejected(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        String transferId = UUID.randomUUID().toString();
        FileOfferPayload badOffer = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                "source.bin", -1, "0".repeat(64), 1024, 1, FileKey.generate().bytes());

        h.receiverHandler.onFileOffer(h.senderId, badOffer);

        assertThat(h.receiverStorage.getTransferState(transferId)).isNull();
    }

    @Test
    void offerExceedingConfiguredMaxAcceptedFileSizeIsRejected(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.maxAcceptedFileSizeBytes = 2048; // small deliberately, so this test doesn't need a huge file
        h.rebuildBoth();
        Path sourceFile = h.writeRandomFile("source.bin", 3000); // real file, genuinely over the 2048 cap

        // A claimed size consistent with itself (matches chunkCount) but over the configured cap.
        String transferId = UUID.randomUUID().toString();
        FileOfferPayload tooLarge = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                "source.bin", 3000, FileChunker.sha256HexOfFile(sourceFile), 1024, FileChunker.chunkCount(3000, 1024),
                FileKey.generate().bytes());

        h.receiverHandler.onFileOffer(h.senderId, tooLarge);

        assertThat(h.receiverStorage.getTransferState(transferId)).isNull();
    }

    @Test
    void offerWithTotalChunksInconsistentWithFileSizeAndChunkSizeIsRejected(@TempDir Path tempDir) throws Exception {
        // The exact case the audit named: a claimed totalChunks wildly disproportionate to the
        // claimed fileSize/chunkSize -- e.g. a small file claiming a huge chunk count -- is
        // exactly what would have made storage.missingChunks(transferId, totalChunks) build a
        // giant result before this fix.
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500);

        String transferId = UUID.randomUUID().toString();
        FileOfferPayload inconsistent = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                "source.bin", 500, FileChunker.sha256HexOfFile(sourceFile), 1024, 1_000_000, FileKey.generate().bytes());

        h.receiverHandler.onFileOffer(h.senderId, inconsistent);

        assertThat(h.receiverStorage.getTransferState(transferId)).isNull();
    }

    @Test
    void chunkWithOutOfRangeIndexIsRejectedBeforeAnyDiskWrite(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500); // 1 chunk: only index 0 is valid
        Path saveFile = h.receiverDir.resolve("received.bin");

        // Offer constructed directly, deliberately not via h.offer() and deliberately never
        // registered with h.senderHandler -- this test needs to control the FileKey (to encrypt
        // its own crafted chunks below with the *correct* key, or ChunkCipher.decrypt would throw
        // on the auth-tag check before ever reaching the bounds check this test targets) and
        // needs acceptFileTransfer's own request/response round trip to come back empty, which it
        // will: a sender that was never told about this transfer can't answer for it.
        FileKey key = FileKey.generate();
        String transferId = UUID.randomUUID().toString();
        String fileHash = FileChunker.sha256HexOfFile(sourceFile);
        FileOfferPayload offer = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                "source.bin", 500, fileHash, 1024, 1, key.bytes());
        h.receiverHandler.onFileOffer(h.senderId, offer);

        h.receiverHandler.acceptFileTransfer(transferId, saveFile);
        assertThat(h.receiverStorage.missingChunks(transferId, 1)).containsExactly(0); // confirms nothing came back

        for (int badIndex : new int[] {-1, 1, 100}) {
            byte[] plaintext = new byte[10];
            var encrypted = ChunkCipher.encrypt(key, badIndex, plaintext,
                    ChunkCipher.aad(transferId, fileHash, badIndex, 1024));
            FileChunkPayload badChunk = new FileChunkPayload(transferId, badIndex, encrypted.nonce(), encrypted.ciphertext());

            h.receiverHandler.onFileChunk(h.senderId, badChunk);
        }

        // Still exactly one chunk missing (index 0) -- none of the bad indices touched state,
        // and critically, the file on disk was never written to at those (wildly out-of-range,
        // in the badIndex=100 case) offsets.
        assertThat(h.receiverStorage.missingChunks(transferId, 1)).containsExactly(0);
    }

    @Test
    void chunkWithPlaintextLongerThanChunkSizeIsRejected(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500);
        Path saveFile = h.receiverDir.resolve("received.bin");

        // See chunkWithOutOfRangeIndexIsRejectedBeforeAnyDiskWrite's comment on why this offer is
        // constructed directly rather than via h.offer().
        FileKey key = FileKey.generate();
        String transferId = UUID.randomUUID().toString();
        String fileHash = FileChunker.sha256HexOfFile(sourceFile);
        FileOfferPayload offer = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                "source.bin", 500, fileHash, 1024, 1, key.bytes());
        h.receiverHandler.onFileOffer(h.senderId, offer);

        h.receiverHandler.acceptFileTransfer(transferId, saveFile);
        assertThat(h.receiverStorage.missingChunks(transferId, 1)).containsExactly(0); // confirms nothing came back

        byte[] oversizedPlaintext = new byte[1024 + 1]; // one byte over chunkSize
        var encrypted = ChunkCipher.encrypt(key, 0, oversizedPlaintext,
                ChunkCipher.aad(transferId, fileHash, 0, 1024)); // correct key & AAD: decrypts fine, so the length check is what's actually under test
        FileChunkPayload oversizedChunk = new FileChunkPayload(transferId, 0, encrypted.nonce(), encrypted.ciphertext());

        h.receiverHandler.onFileChunk(h.senderId, oversizedChunk);

        assertThat(h.receiverStorage.missingChunks(transferId, 1)).containsExactly(0); // still missing, not written
    }

    @Test
    void chunkRequestWithOutOfRangeIndicesIsIgnoredForThoseIndicesOnly(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500); // 1 chunk: only index 0 is valid
        FileKey key = FileKey.generate();
        String transferId = UUID.randomUUID().toString();
        h.senderHandler.registerOutgoingTransfer(transferId, sourceFile, key, 1024,
                h.receiverId, "/ip4/10.0.0.2/tcp/9000/p2p/" + h.receiverId.value(), null);

        AtomicInteger chunksSent = new AtomicInteger();
        h.senderHandler.attach((target, direct, relay, msg) -> {
            chunksSent.incrementAndGet();
            return CompletableFuture.completedFuture(ConnectivityStatus.DIRECT);
        }, h.senderId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value());

        h.senderHandler.onFileChunkRequest(h.receiverId,
                new FileChunkRequestPayload(transferId, new int[] {-1, 0, 5, 1000}));

        // Only index 0 (the one genuinely valid index for a 1-chunk transfer) should have
        // resulted in a send -- the out-of-range ones silently ignored, not attempted.
        assertThat(chunksSent.get()).isEqualTo(1);
    }

    @Test
    void senderEmitsProgressAndCompletedEventsAcrossChunks(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("sender-progress.bin", 2500); // 3 chunks
        Path saveFile = h.receiverDir.resolve("received.bin");

        List<Harness.CapturedEvent> senderEvents = new CopyOnWriteArrayList<>();
        h.senderListener = h.captureInto(senderEvents);

        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        assertThat(senderEvents).extracting(Harness.CapturedEvent::state)
                .containsExactly(
                        TransferState.IN_PROGRESS,
                        TransferState.IN_PROGRESS,
                        TransferState.COMPLETED);
    }

    @Test
    void partialWindowChunkRequestEmitsInProgressNotCompleted(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("multi-window.bin", 40 * 1024); // 40 chunks (> 32 window size)
        FileKey key = FileKey.generate();
        String transferId = UUID.randomUUID().toString();

        List<int[]> emittedProgress = new CopyOnWriteArrayList<>();
        List<TransferState> emittedStates = new CopyOnWriteArrayList<>();
        DefaultFileTransferHandler sender = new DefaultFileTransferHandler(h.senderStorage, new DaemonEventListener() {
            @Override
            public void onFileTransferProgress(String id, int chunksReceived, int totalChunks, TransferState state) {
                emittedProgress.add(new int[]{chunksReceived, totalChunks});
                emittedStates.add(state);
            }
        });
        sender.attach((target, direct, relay, msg) -> CompletableFuture.completedFuture(ConnectivityStatus.DIRECT),
                h.senderId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value());
        sender.registerOutgoingTransfer(transferId, sourceFile, key, 1024,
                h.receiverId, "/ip4/10.0.0.2/tcp/9000/p2p/" + h.receiverId.value(), null);

        // Request 2 chunks (< default 32-chunk window): must stay IN_PROGRESS, never COMPLETED.
        sender.onFileChunkRequest(h.receiverId, new FileChunkRequestPayload(transferId, new int[]{0, 1}));
        assertThat(emittedStates).doesNotContain(TransferState.COMPLETED);
        assertThat(emittedStates.get(emittedStates.size() - 1)).isEqualTo(TransferState.IN_PROGRESS);
        assertThat(emittedProgress.get(emittedProgress.size() - 1)).containsExactly(2, 40);
        assertThat(h.senderStorage.getTransferState(transferId)).isEqualTo(TransferState.IN_PROGRESS);

        // Serve remaining chunks in two batches: 2..33 (32 chunks) and 34..39 (6 chunks).
        int[] window1 = java.util.stream.IntStream.rangeClosed(2, 33).toArray();
        sender.onFileChunkRequest(h.receiverId, new FileChunkRequestPayload(transferId, window1));
        assertThat(emittedStates).doesNotContain(TransferState.COMPLETED);

        int[] window2 = java.util.stream.IntStream.rangeClosed(34, 39).toArray();
        sender.onFileChunkRequest(h.receiverId, new FileChunkRequestPayload(transferId, window2));
        assertThat(emittedStates).doesNotContain(TransferState.COMPLETED); // sent is not received

        sender.onFileChunkRequest(h.receiverId, new FileChunkRequestPayload(transferId, new int[0]));
        assertThat(emittedStates.get(emittedStates.size() - 1)).isEqualTo(TransferState.COMPLETED);
        assertThat(emittedProgress.get(emittedProgress.size() - 1)).containsExactly(40, 40);
        assertThat(h.senderStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
    }

    @Test
    void senderEmitsFailedWhenChunkSendIsUnreachable(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("unreachable.bin", 500);
        FileKey key = FileKey.generate();
        String transferId = UUID.randomUUID().toString();

        List<Harness.CapturedEvent> senderEvents = new CopyOnWriteArrayList<>();
        DefaultFileTransferHandler failingSender = new DefaultFileTransferHandler(
                h.senderStorage, h.captureInto(senderEvents));
        failingSender.attach((target, direct, relay, msg) ->
                CompletableFuture.completedFuture(ConnectivityStatus.UNREACHABLE),
                h.senderId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value());
        failingSender.registerOutgoingTransfer(transferId, sourceFile, key, 1024,
                h.receiverId, "/ip4/10.0.0.2/tcp/9000/p2p/" + h.receiverId.value(), null);

        failingSender.onFileChunkRequest(h.receiverId, new FileChunkRequestPayload(transferId, new int[]{0}));

        assertThat(senderEvents).extracting(Harness.CapturedEvent::state)
                .containsExactly(TransferState.FAILED);
    }

    @Test
    void stagesIncomingChunksInPartFileMovesOnCompletionAndDeletesPartOnHashFailure(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("app.exe", 3500); // 4 chunks
        Path finalExe = h.receiverDir.resolve("app.exe");
        Path partFile = h.receiverDir.resolve("app.exe.part");

        h.senderChunkFilter = chunk -> chunk.chunkIndex() < 2;
        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, finalExe);

        // Mid-transfer: chunks are written to the .part staging file; the final .exe does not exist yet.
        assertThat(Files.exists(partFile)).isTrue();
        assertThat(Files.exists(finalExe)).isFalse();
        assertThat(h.receiverStorage.missingChunks(transferId, 4)).containsExactly(2, 3);

        // Simulate clean daemon restart while staged: close() releases the .part handle so it can resume cleanly.
        h.rebuildReceiverHandlerSimulatingRestart();
        h.senderChunkFilter = chunk -> true;
        h.receiverHandler.retryStalledIncomingWindows(1, 4);

        assertThat(Files.exists(partFile)).isFalse();
        assertThat(Files.readAllBytes(finalExe)).isEqualTo(Files.readAllBytes(sourceFile));
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);

        // Corrupt hash failure must remove the corrupt .part file and never create finalFile.
        Path badSource = h.writeRandomFile("bad.exe", 1500);
        Path badFinal = h.receiverDir.resolve("bad.exe");
        Path badPart = h.receiverDir.resolve("bad.exe.part");
        h.nextOfferFileHashOverride = "0".repeat(64);
        String badId = h.offer(badSource);
        h.receiverHandler.acceptFileTransfer(badId, badFinal);

        assertThat(h.receiverStorage.getTransferState(badId)).isEqualTo(TransferState.FAILED);
        assertThat(Files.exists(badPart)).isFalse();
        assertThat(Files.exists(badFinal)).isFalse();
    }

    @Test
    void windowedRequestsTransferFileInBoundedBatchesAndEmitCompletedOnlyAfterFinalBatch(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        h.senderHandler.setChunkWindowSize(3);
        h.receiverHandler.setChunkWindowSize(3);

        List<Harness.CapturedEvent> senderEvents = new CopyOnWriteArrayList<>();
        h.senderListener = h.captureInto(senderEvents);

        List<Integer> requestBatchSizes = new CopyOnWriteArrayList<>();
        h.onSenderChunkRequestObserved = req -> requestBatchSizes.add(req.missingChunkIndices().length);

        Path sourceFile = h.writeRandomFile("windowed.bin", 9500); // 10 chunks: batches of 3, 3, 3, 1
        Path saveFile = h.receiverDir.resolve("windowed-out.bin");

        String transferId = h.offer(sourceFile);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        assertThat(requestBatchSizes).containsExactly(3, 3, 3, 1);
        assertThat(Files.readAllBytes(saveFile)).isEqualTo(Files.readAllBytes(sourceFile));
        assertThat(h.receiverStorage.getTransferState(transferId)).isEqualTo(TransferState.COMPLETED);
        assertThat(senderEvents).extracting(Harness.CapturedEvent::state)
                .filteredOn(state -> state == TransferState.COMPLETED)
                .hasSize(1);
    }

    @Test
    void chunkEncryptedUnderDifferentTransferOrAadMetadataFailsAuthentication(@TempDir Path tempDir) throws Exception {
        Harness h = new Harness(tempDir, 1024);
        Path sourceFile = h.writeRandomFile("source.bin", 500);
        Path saveFile = h.receiverDir.resolve("received.bin");
        String fileHash = FileChunker.sha256HexOfFile(sourceFile);

        FileKey key = FileKey.generate();
        String transferId = UUID.randomUUID().toString();
        FileOfferPayload offer = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + h.senderId.value(),
                "source.bin", 500, fileHash, 1024, 1, key.bytes());
        h.receiverHandler.onFileOffer(h.senderId, offer);
        h.receiverHandler.acceptFileTransfer(transferId, saveFile);

        byte[] payload = "spliced chunk".getBytes();
        var wrongTransfer = ChunkCipher.encrypt(key, 0, payload, ChunkCipher.aad("other-transfer", fileHash, 0, 1024));
        var wrongHash = ChunkCipher.encrypt(key, 0, payload, ChunkCipher.aad(transferId, "b".repeat(64), 0, 1024));
        var wrongChunkSize = ChunkCipher.encrypt(key, 0, payload, ChunkCipher.aad(transferId, fileHash, 0, 512));

        for (var crafted : List.of(wrongTransfer, wrongHash, wrongChunkSize)) {
            assertThatThrownBy(() -> h.receiverHandler.onFileChunk(h.senderId,
                    new FileChunkPayload(transferId, 0, crafted.nonce(), crafted.ciphertext())))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("failed authentication");
        }
        assertThat(h.receiverStorage.missingChunks(transferId, 1)).containsExactly(0);
    }


    /** Wires two independent DefaultFileTransferHandler instances together via a fake transport. */
    private class Harness {
        final PeerId senderId = new PeerId("12D3KooWSender1111111111111111111111111111111111");
        final PeerId receiverId = new PeerId("12D3KooWReceiver222222222222222222222222222222222");
        final Path senderDir;
        final Path receiverDir;
        final int chunkSize;
        final StorageService senderStorage;
        final StorageService receiverStorage;
        DefaultFileTransferHandler senderHandler;
        DefaultFileTransferHandler receiverHandler;
        DaemonEventListener senderListener = DaemonEventListener.NONE;
        DaemonEventListener receiverListener = DaemonEventListener.NONE;
        Consumer<FileChunkRequestPayload> onSenderChunkRequestObserved = req -> {
        };
        java.util.function.Predicate<FileChunkPayload> senderChunkFilter = chunk -> true;
        String nextOfferFileHashOverride = null;
        // pre-m6h-hardening-plan.md finding C-3: lets a test exercise the configurable max-file-
        // size rejection without actually writing a multi-gigabyte file. Must be set before
        // rebuildBoth() runs (either in a Harness subclass-style pre-set, or by calling
        // rebuildBoth() again after changing it) since it's only read when the receiver handler
        // is constructed.
        long maxAcceptedFileSizeBytes = DefaultFileTransferHandler.DEFAULT_MAX_ACCEPTED_FILE_SIZE_BYTES;

        private final DaemonEventListener senderListenerDelegate = new DaemonEventListener() {
            @Override
            public void onFileTransferProgress(String transferId, int chunksReceived, int totalChunks, TransferState state) {
                senderListener.onFileTransferProgress(transferId, chunksReceived, totalChunks, state);
            }
        };

        private final DaemonEventListener receiverListenerDelegate = new DaemonEventListener() {
            @Override
            public void onFileOfferReceived(String transferId, PeerId sender, String fileName, long fileSize) {
                receiverListener.onFileOfferReceived(transferId, sender, fileName, fileSize);
            }

            @Override
            public void onFileTransferProgress(String transferId, int chunksReceived, int totalChunks, TransferState state) {
                receiverListener.onFileTransferProgress(transferId, chunksReceived, totalChunks, state);
            }
        };

        Harness(Path tempDir, int chunkSize) throws Exception {
            this.chunkSize = chunkSize;
            senderDir = Files.createDirectory(tempDir.resolve("sender-files"));
            receiverDir = Files.createDirectory(tempDir.resolve("receiver-files"));
            senderDb = SqliteDatabase.openOrCreate(Files.createDirectory(tempDir.resolve("sender-db")));
            receiverDb = SqliteDatabase.openOrCreate(Files.createDirectory(tempDir.resolve("receiver-db")));
            this.senderStorage = new SqliteStorageService(senderDb);
            this.receiverStorage = new SqliteStorageService(receiverDb);
            rebuildBoth();
        }

        void rebuildBoth() {
            senderHandler = new DefaultFileTransferHandler(senderStorage, senderListenerDelegate);
            receiverHandler = new DefaultFileTransferHandler(receiverStorage, receiverListenerDelegate,
                    DefaultFileTransferHandler.DEFAULT_OUTGOING_TRANSFER_TTL, maxAcceptedFileSizeBytes);
            senderHandler.attach(this::routeFromSender, senderId, "/ip4/10.0.0.1/tcp/9000/p2p/" + senderId.value());
            receiverHandler.attach(this::routeFromReceiver, receiverId, "/ip4/10.0.0.2/tcp/9000/p2p/" + receiverId.value());
            // F-6: the production default is strict. These tests are about the transfer protocol, not
            // address policy, and their fake addresses (10.0.0.x) are not on this machine's subnets,
            // so they say so explicitly. Address policy has its own tests.
            senderHandler.setDialPolicy(DialPolicy.permitAll());
            receiverHandler.setDialPolicy(DialPolicy.permitAll());
        }

        /** When set, the receiver's "I have the whole file" confirmation is lost on the way. */
        boolean dropConfirmations;

        void rebuildSenderHandlerSimulatingRestart() {
            senderHandler.close();
            senderHandler = new DefaultFileTransferHandler(senderStorage, senderListenerDelegate);
            senderHandler.attach(this::routeFromSender, senderId, "/ip4/10.0.0.1/tcp/9000/p2p/" + senderId.value());
            senderHandler.setDialPolicy(DialPolicy.permitAll());
        }

        void rebuildReceiverHandlerSimulatingRestart() {
            if (receiverHandler != null) {
                receiverHandler.close();
            }
            receiverHandler = new DefaultFileTransferHandler(receiverStorage, receiverListenerDelegate);
            receiverHandler.attach(this::routeFromReceiver, receiverId, "/ip4/10.0.0.2/tcp/9000/p2p/" + receiverId.value());
            receiverHandler.setDialPolicy(DialPolicy.permitAll());
        }

        Path writeRandomFile(String name, int size) throws Exception {
            Path file = senderDir.resolve(name);
            byte[] data = new byte[size];
            new Random(42).nextBytes(data);
            Files.write(file, data);
            return file;
        }

        String offer(Path sourceFile) throws Exception {
            return offerClaimingSenderAddress(sourceFile, "/ip4/10.0.0.1/tcp/9000/p2p/" + senderId.value());
        }

        /** An offer whose self-reported {@code senderAddress} is whatever the (possibly hostile) sender chooses to write. */
        String offerClaimingSenderAddress(Path sourceFile, String claimedSenderAddress) throws Exception {
            long fileSize = Files.size(sourceFile);
            int totalChunks = FileChunker.chunkCount(fileSize, chunkSize);
            String fileHash = nextOfferFileHashOverride != null ? nextOfferFileHashOverride : FileChunker.sha256HexOfFile(sourceFile);
            nextOfferFileHashOverride = null;
            FileKey fileKey = FileKey.generate();
            String transferId = UUID.randomUUID().toString();

            senderHandler.registerOutgoingTransfer(transferId, sourceFile, fileKey, fileHash, chunkSize,
                    receiverId, "/ip4/10.0.0.2/tcp/9000/p2p/" + receiverId.value(), null);

            FileOfferPayload offer = new FileOfferPayload(transferId, claimedSenderAddress,
                    sourceFile.getFileName().toString(), fileSize, fileHash, chunkSize, totalChunks, fileKey.bytes());
            receiverHandler.onFileOffer(senderId, offer);
            return transferId;
        }

        void reOffer(String transferId, Path sourceFile) throws Exception {
            long fileSize = Files.size(sourceFile);
            int totalChunks = FileChunker.chunkCount(fileSize, chunkSize);
            String fileHash = FileChunker.sha256HexOfFile(sourceFile);
            FileKey freshKey = FileKey.generate(); // a real re-offer reuses the same key; a fresh one proves the same thing here
            senderHandler.registerOutgoingTransfer(transferId, sourceFile, freshKey, chunkSize,
                    receiverId, "/ip4/10.0.0.2/tcp/9000/p2p/" + receiverId.value(), null);
            FileOfferPayload offer = new FileOfferPayload(transferId, "/ip4/10.0.0.1/tcp/9000/p2p/" + senderId.value(),
                    sourceFile.getFileName().toString(), fileSize, fileHash, chunkSize, totalChunks, freshKey.bytes());
            receiverHandler.onFileOffer(senderId, offer);
        }

        CompletableFuture<ConnectivityStatus> routeFromSender(PeerId target, String direct, String relay, FileTransferMessage message) {
            if (message instanceof FileChunkPayload chunk) {
                if (senderChunkFilter.test(chunk)) {
                    receiverHandler.onFileChunk(senderId, chunk);
                }
            }
            return CompletableFuture.completedFuture(ConnectivityStatus.DIRECT);
        }

        /** The direct address each receiver-side send was given (null = no direct attempt, i.e. relay only). */
        final List<String> receiverDirectAddresses = new CopyOnWriteArrayList<>();
        /** The peer each receiver-side send was addressed to (parallel to {@link #receiverDirectAddresses}). */
        final List<PeerId> receiverTargets = new CopyOnWriteArrayList<>();

        CompletableFuture<ConnectivityStatus> routeFromReceiver(PeerId target, String direct, String relay, FileTransferMessage message) {
            receiverDirectAddresses.add(direct);
            receiverTargets.add(target);
            if (message instanceof FileChunkRequestPayload req) {
                if (dropConfirmations && req.missingChunkIndices().length == 0) {
                    return CompletableFuture.completedFuture(ConnectivityStatus.UNREACHABLE);
                }
                if (req.missingChunkIndices().length > 0) {
                    onSenderChunkRequestObserved.accept(req);
                }
                senderHandler.onFileChunkRequest(receiverId, req);
            }
            return CompletableFuture.completedFuture(ConnectivityStatus.DIRECT);
        }

        record CapturedEvent(String type, TransferState state) {
        }

        DaemonEventListener captureInto(List<CapturedEvent> sink) {
            return new DaemonEventListener() {
                @Override
                public void onFileOfferReceived(String transferId, PeerId sender, String fileName, long fileSize) {
                    sink.add(new CapturedEvent("offer", null));
                }

                @Override
                public void onFileTransferProgress(String transferId, int chunksReceived, int totalChunks, TransferState state) {
                    sink.add(new CapturedEvent("progress", state));
                }
            };
        }
    }
}
