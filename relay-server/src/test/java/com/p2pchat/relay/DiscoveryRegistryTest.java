package com.p2pchat.relay;

import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.model.PeerId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** F-7b: {@link DiscoveryRegistry} validates signatures on publish, enforces size/count/rate bounds, and evicts expired records. */
class DiscoveryRegistryTest {

    private AtomicLong clock;
    private DiscoveryRegistry registry;

    @BeforeEach
    void setUp() {
        clock = new AtomicLong(1_000_000L);
        registry = new DiscoveryRegistry(
                DiscoveryRegistry.DEFAULT_MAX_RECORD_BYTES,
                DiscoveryRegistry.DEFAULT_MAX_RECORDS,
                DiscoveryRegistry.DEFAULT_MAX_PUBLISHES_PER_WINDOW,
                DiscoveryRegistry.DEFAULT_RATE_WINDOW,
                clock::get);
    }

    @AfterEach
    void tearDown() {
        if (registry != null) {
            registry.close();
        }
    }

    @Test
    void publishesVerifiesAndOverwritesValidSignedRecord() throws Exception {
        SignedIdentity id = generateSignedIdentity();
        byte[] v1 = signedWire(id, "/ip4/203.0.113.5/tcp/9000/p2p/" + id.peerId, clock.get() + 60_000L, 1L);
        byte[] v2 = signedWire(id, "/ip4/203.0.113.6/tcp/9000/p2p/" + id.peerId, clock.get() + 120_000L, 2L);

        registry.onPublish(PeerId.of(id.peerId), v1);
        assertThat(registry.onLookup(id.peerId)).isEqualTo(v1);

        registry.onPublish(PeerId.of(id.peerId), v2);
        assertThat(registry.onLookup(id.peerId)).isEqualTo(v2);
    }

    @Test
    void lookupNonExistentRecordReturnsNull() {
        assertThat(registry.onLookup("12D3KooWUnknownPeer")).isNull();
    }

    @Test
    void rejectsUnsignedForgedOrExpiredRecordsOnPublish() throws Exception {
        SignedIdentity alice = generateSignedIdentity();
        SignedIdentity bob = generateSignedIdentity();

        // Unsigned / non-record garbage bytes
        registry.onPublish(PeerId.of(alice.peerId), "not-a-signed-record".getBytes());
        assertThat(registry.onLookup(alice.peerId)).isNull();

        // Cross-peer signature substitution
        byte[] bobsWirePublishedAsAlice = signedWire(bob, "/ip4/203.0.113.5/tcp/9000/p2p/" + bob.peerId, clock.get() + 60_000L, 1L);
        registry.onPublish(PeerId.of(alice.peerId), bobsWirePublishedAsAlice);
        assertThat(registry.onLookup(alice.peerId)).isNull();

        // Already-expired record
        byte[] expiredWire = signedWire(alice, "/ip4/203.0.113.5/tcp/9000/p2p/" + alice.peerId, clock.get() - 1_000L, 1L);
        registry.onPublish(PeerId.of(alice.peerId), expiredWire);
        assertThat(registry.onLookup(alice.peerId)).isNull();
        assertThat(registry.rejectedInvalidCount()).isEqualTo(3L);
    }

    @Test
    void rejectsImmortalMaxValueTtlAndSequenceRollbackPublishes() throws Exception {
        SignedIdentity alice = generateSignedIdentity();
        byte[] immortal = signedWire(alice, "/ip4/203.0.113.5/tcp/9000/p2p/" + alice.peerId, Long.MAX_VALUE, 1L);
        registry.onPublish(PeerId.of(alice.peerId), immortal);
        assertThat(registry.onLookup(alice.peerId)).isNull();

        byte[] seq5 = signedWire(alice, "/ip4/203.0.113.5/tcp/9000/p2p/" + alice.peerId, clock.get() + 60_000L, 5L);
        byte[] seq4 = signedWire(alice, "/ip4/203.0.113.6/tcp/9000/p2p/" + alice.peerId, clock.get() + 60_000L, 4L);
        registry.onPublish(PeerId.of(alice.peerId), seq5);
        registry.onPublish(PeerId.of(alice.peerId), seq4);

        assertThat(registry.onLookup(alice.peerId)).isEqualTo(seq5);
        assertThat(registry.rejectedInvalidCount()).isEqualTo(2L);
    }

    @Test
    void acceptsSmallClockSkewOverMaxTtlAndRejectsEightDayRecord() throws Exception {
        SignedIdentity alice = generateSignedIdentity();
        long sevenDaysPlusFiveMin = clock.get()
                + DiscoveryRegistry.DEFAULT_MAX_RECORD_TTL.toMillis()
                + Duration.ofMinutes(5).toMillis();
        byte[] skewed = signedWire(alice, "/ip4/203.0.113.5/tcp/9000/p2p/" + alice.peerId, sevenDaysPlusFiveMin, 1L);
        registry.onPublish(PeerId.of(alice.peerId), skewed);
        assertThat(registry.onLookup(alice.peerId)).isEqualTo(skewed);

        long eightDays = clock.get() + Duration.ofDays(8).toMillis();
        byte[] tooLong = signedWire(alice, "/ip4/203.0.113.5/tcp/9000/p2p/" + alice.peerId, eightDays, 2L);
        registry.onPublish(PeerId.of(alice.peerId), tooLong);
        assertThat(registry.onLookup(alice.peerId)).isEqualTo(skewed);
        assertThat(registry.rejectedInvalidCount()).isEqualTo(1L);
    }

    @Test
    void rejectsOversizeRecordWithoutDecoding() throws Exception {
        registry.close();
        registry = new DiscoveryRegistry(32, 100, 10, Duration.ofMinutes(1), clock::get);
        SignedIdentity alice = generateSignedIdentity();
        byte[] validButOver32 = signedWire(alice, "/ip4/203.0.113.5/tcp/9000/p2p/" + alice.peerId, clock.get() + 60_000L, 1L);

        registry.onPublish(PeerId.of(alice.peerId), validButOver32);

        assertThat(registry.onLookup(alice.peerId)).isNull();
        assertThat(registry.rejectedOversizeCount()).isEqualTo(1L);
    }

    @Test
    void enforcesRecordCapacityAfterEvictingExpiredAndExpiresOnLookup() throws Exception {
        registry.close();
        registry = new DiscoveryRegistry(64 * 1024, 2, 10, Duration.ofMinutes(1), clock::get);

        SignedIdentity p1 = generateSignedIdentity();
        SignedIdentity p2 = generateSignedIdentity();
        SignedIdentity p3 = generateSignedIdentity();

        byte[] r1 = signedWire(p1, "/ip4/203.0.113.1/tcp/9000/p2p/" + p1.peerId, clock.get() + 1_000L, 1L);
        byte[] r2 = signedWire(p2, "/ip4/203.0.113.2/tcp/9000/p2p/" + p2.peerId, clock.get() + 60_000L, 1L);
        byte[] r3 = signedWire(p3, "/ip4/203.0.113.3/tcp/9000/p2p/" + p3.peerId, clock.get() + 60_000L, 1L);

        registry.onPublish(PeerId.of(p1.peerId), r1);
        registry.onPublish(PeerId.of(p2.peerId), r2);
        assertThat(registry.size()).isEqualTo(2);

        // At capacity with none expired: p3 is rejected.
        registry.onPublish(PeerId.of(p3.peerId), r3);
        assertThat(registry.onLookup(p3.peerId)).isNull();
        assertThat(registry.rejectedCapacityCount()).isEqualTo(1L);

        // Once p1 expires, capacity pressure evicts p1 so p3 is accepted cleanly.
        clock.addAndGet(2_000L);
        registry.onPublish(PeerId.of(p3.peerId), r3);
        assertThat(registry.onLookup(p1.peerId)).isNull();
        assertThat(registry.onLookup(p3.peerId)).isEqualTo(r3);
        assertThat(registry.size()).isEqualTo(2);
    }

    @Test
    void rateLimitsFrequentPublishesPerPublisher() throws Exception {
        registry.close();
        registry = new DiscoveryRegistry(64 * 1024, 100, 2, Duration.ofSeconds(30), clock::get);

        SignedIdentity alice = generateSignedIdentity();
        byte[] r1 = signedWire(alice, "/ip4/203.0.113.1/tcp/9000/p2p/" + alice.peerId, clock.get() + 60_000L, 1L);
        byte[] r2 = signedWire(alice, "/ip4/203.0.113.2/tcp/9000/p2p/" + alice.peerId, clock.get() + 60_000L, 2L);
        byte[] r3 = signedWire(alice, "/ip4/203.0.113.3/tcp/9000/p2p/" + alice.peerId, clock.get() + 60_000L, 3L);

        registry.onPublish(PeerId.of(alice.peerId), r1);
        registry.onPublish(PeerId.of(alice.peerId), r2);
        registry.onPublish(PeerId.of(alice.peerId), r3);

        assertThat(registry.rejectedRateLimitCount()).isEqualTo(1L);
        assertThat(registry.onLookup(alice.peerId)).isEqualTo(r2);

        clock.addAndGet(30_001L);
        registry.onPublish(PeerId.of(alice.peerId), r3);
        assertThat(registry.onLookup(alice.peerId)).isEqualTo(r3);
    }

    @Test
    void periodicEvictionRemovesExpiredRecordsWithoutLookup() throws Exception {
        SignedIdentity alice = generateSignedIdentity();
        byte[] shortLived = signedWire(alice, "/ip4/203.0.113.1/tcp/9000/p2p/" + alice.peerId, clock.get() + 50L, 1L);
        registry.onPublish(PeerId.of(alice.peerId), shortLived);
        assertThat(registry.size()).isEqualTo(1);

        registry.startPeriodicEviction(Duration.ofMillis(20));
        clock.addAndGet(100L);

        long deadline = System.currentTimeMillis() + 3_000L;
        while (registry.size() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        assertThat(registry.size()).isZero();
    }

    private static byte[] signedWire(SignedIdentity id, String addr, long expiresAt, long seq) {
        DiscoveryRecord rec = new DiscoveryRecord(List.of(addr), null, null, expiresAt, seq, expiresAt - 1_000L);
        return DiscoveryRecordCodec.encodeSigned(rec, id.rawPublicKey, id.rawPrivateKeySeed);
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
