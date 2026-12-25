package com.p2pchat.relay;

import com.p2pchat.discovery.DiscoveryHandles;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.model.PeerId;
import com.p2pchat.storage.SqliteDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class SqliteDiscoveryRegistryPersistenceTest {

    @TempDir
    Path tempDir;

    @Test
    void publishedRecordsAndHandlesSurviveRestart() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        SignedIdentity alice = generateSignedIdentity();
        byte[] aliceWire = signedWire(
                alice, "/ip4/203.0.113.5/tcp/9300/p2p/" + alice.peerId,
                clock.get() + 60_000L, 3L, "alice", "Alice");

        try (SqliteDatabase db = SqliteDiscoveryRecordStore.openDatabase(tempDir);
             DiscoveryRegistry registry = openRegistry(db, clock)) {
            registry.onPublish(PeerId.of(alice.peerId), aliceWire);
            assertThat(registry.size()).isEqualTo(1);
            assertThat(registry.onLookup("@alice")).isEqualTo(aliceWire);
        }

        try (SqliteDatabase db = SqliteDiscoveryRecordStore.openDatabase(tempDir);
             DiscoveryRegistry reopened = openRegistry(db, clock)) {
            assertThat(reopened.size()).isEqualTo(1);
            assertThat(reopened.onLookup(alice.peerId)).isEqualTo(aliceWire);
            assertThat(reopened.onLookup("@alice")).isEqualTo(aliceWire);
        }
    }

    @Test
    void handleOwnershipAndSequenceRollbackRemainEnforcedAcrossRestart() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        SignedIdentity alice = generateSignedIdentity();
        SignedIdentity bob = generateSignedIdentity();

        byte[] aliceSeq3 = signedWire(
                alice, "/ip4/203.0.113.5/tcp/9300/p2p/" + alice.peerId,
                clock.get() + 60_000L, 3L, "alice", "Alice");
        byte[] bobHijack = signedWire(
                bob, "/ip4/203.0.113.6/tcp/9300/p2p/" + bob.peerId,
                clock.get() + 60_000L, 1L, "alice", "Bob");
        byte[] aliceSeq2 = signedWire(
                alice, "/ip4/203.0.113.7/tcp/9300/p2p/" + alice.peerId,
                clock.get() + 60_000L, 2L, "alice", "Alice");
        byte[] aliceSeq4 = signedWire(
                alice, "/ip4/203.0.113.8/tcp/9300/p2p/" + alice.peerId,
                clock.get() + 120_000L, 4L, "alice", "Alice Updated");

        try (SqliteDatabase db = SqliteDiscoveryRecordStore.openDatabase(tempDir);
             DiscoveryRegistry registry = openRegistry(db, clock)) {
            registry.onPublish(PeerId.of(alice.peerId), aliceSeq3);
        }

        try (SqliteDatabase db = SqliteDiscoveryRecordStore.openDatabase(tempDir);
             DiscoveryRegistry reopened = openRegistry(db, clock)) {
            reopened.onPublish(PeerId.of(bob.peerId), bobHijack);
            assertThat(reopened.rejectedInvalidCount()).isEqualTo(1L);
            assertThat(reopened.onLookup("@alice")).isEqualTo(aliceSeq3);

            reopened.onPublish(PeerId.of(alice.peerId), aliceSeq2);
            assertThat(reopened.rejectedInvalidCount()).isEqualTo(2L);
            assertThat(reopened.onLookup(alice.peerId)).isEqualTo(aliceSeq3);

            reopened.onPublish(PeerId.of(alice.peerId), aliceSeq4);
            assertThat(reopened.onLookup("@alice")).isEqualTo(aliceSeq4);
        }

        try (SqliteDatabase db = SqliteDiscoveryRecordStore.openDatabase(tempDir);
             DiscoveryRegistry third = openRegistry(db, clock)) {
            assertThat(third.size()).isEqualTo(1);
            assertThat(third.onLookup(alice.peerId)).isEqualTo(aliceSeq4);
            assertThat(third.onLookup("@alice")).isEqualTo(aliceSeq4);
        }
    }

    @Test
    void expiredRecordsPurgedOnRestartAndOnEviction() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        SignedIdentity alice = generateSignedIdentity();
        SignedIdentity bob = generateSignedIdentity();
        SignedIdentity charlie = generateSignedIdentity();

        byte[] aliceShort = signedWire(
                alice, "/ip4/203.0.113.1/tcp/9300/p2p/" + alice.peerId,
                clock.get() + 1_000L, 1L, "alice", "Alice");
        byte[] bobLong = signedWire(
                bob, "/ip4/203.0.113.2/tcp/9300/p2p/" + bob.peerId,
                clock.get() + 60_000L, 1L, "bob", "Bob");

        try (SqliteDatabase db = SqliteDiscoveryRecordStore.openDatabase(tempDir);
             DiscoveryRegistry registry = openRegistry(db, clock)) {
            registry.onPublish(PeerId.of(alice.peerId), aliceShort);
            registry.onPublish(PeerId.of(bob.peerId), bobLong);
            assertThat(registry.size()).isEqualTo(2);
        }

        clock.addAndGet(5_000L);
        byte[] charlieClaimsAlice = signedWire(
                charlie, "/ip4/203.0.113.3/tcp/9300/p2p/" + charlie.peerId,
                clock.get() + 30_000L, 1L, "alice", "Charlie");

        try (SqliteDatabase db = SqliteDiscoveryRecordStore.openDatabase(tempDir);
             DiscoveryRegistry reopened = openRegistry(db, clock)) {
            assertThat(reopened.size()).isEqualTo(1);
            assertThat(reopened.onLookup("@alice")).isNull();
            assertThat(reopened.onLookup("@bob")).isEqualTo(bobLong);

            reopened.onPublish(PeerId.of(charlie.peerId), charlieClaimsAlice);
            assertThat(reopened.onLookup("@alice")).isEqualTo(charlieClaimsAlice);

            // Advance past Bob's and Charlie's expiry and evict explicitly.
            clock.addAndGet(60_000L);
            assertThat(reopened.evictExpired(clock.get())).isEqualTo(2);
            assertThat(reopened.size()).isZero();
        }

        // Rewind clock and reopen to confirm evictExpired deleted the rows from SQLite itself.
        clock.set(1_000_000L);
        try (SqliteDatabase db = SqliteDiscoveryRecordStore.openDatabase(tempDir);
             DiscoveryRegistry afterEvict = openRegistry(db, clock)) {
            assertThat(afterEvict.size()).isZero();
            assertThat(afterEvict.onLookup(bob.peerId)).isNull();
            assertThat(afterEvict.onLookup("@alice")).isNull();
        }
    }

    private static DiscoveryRegistry openRegistry(SqliteDatabase db, AtomicLong clock) {
        return new DiscoveryRegistry(
                DiscoveryRegistry.DEFAULT_MAX_RECORD_BYTES,
                DiscoveryRegistry.DEFAULT_MAX_RECORDS,
                DiscoveryRegistry.DEFAULT_MAX_PUBLISHES_PER_WINDOW,
                DiscoveryRegistry.DEFAULT_RATE_WINDOW,
                DiscoveryRegistry.DEFAULT_MAX_RECORD_TTL,
                clock::get,
                new SqliteDiscoveryRecordStore(db));
    }

    private static byte[] signedWire(SignedIdentity id, String addr, long expiresAt, long seq,
                                     String handle, String displayName) {
        DiscoveryRecord rec = new DiscoveryRecord(List.of(addr), null, null, expiresAt, seq, expiresAt - 1_000L);
        return DiscoveryRecordCodec.encodeSigned(
                rec, id.rawPublicKey, id.rawPrivateKeySeed, DiscoveryHandles.buildExtensions(handle, displayName));
    }

    private record SignedIdentity(byte[] rawPublicKey, byte[] rawPrivateKeySeed, String peerId) {
    }

    private static SignedIdentity generateSignedIdentity() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] rawPublicKey = Ed25519RecordKeys.rawPublicKeyFromX509(kp.getPublic().getEncoded());
        byte[] pkcs8 = kp.getPrivate().getEncoded();
        byte[] rawPrivateKeySeed = Arrays.copyOfRange(pkcs8, pkcs8.length - 32, pkcs8.length);
        String peerId = Ed25519RecordKeys.peerIdFromRawPublicKey(rawPublicKey);
        return new SignedIdentity(rawPublicKey, rawPrivateKeySeed, peerId);
    }
}
