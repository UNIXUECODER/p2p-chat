package com.p2pchat.relay;

import com.p2pchat.discovery.DiscoveryHandles;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.Ed25519RecordKeys;
import com.p2pchat.model.PeerId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.EdECPrivateKeySpec;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class DiscoveryRegistryHandleTest {

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final DiscoveryRegistry registry = new DiscoveryRegistry(
            64 * 1024, 1_000, 20, Duration.ofMinutes(1), Duration.ofDays(7), clock::get);

    @AfterEach
    void tearDown() {
        registry.close();
    }

    @Test
    void indexesSignedHandlesBlocksCollisionsRotatesAndReleasesOnExpiry() throws Exception {
        TestPeer alice = new TestPeer();
        TestPeer bob = new TestPeer();

        byte[] aliceRec1 = alice.signRecord("@alice", "Alice", 1L, clock.get() + 60_000L);
        registry.onPublish(alice.peerId, aliceRec1);

        assertThat(registry.onLookup("@alice")).isEqualTo(aliceRec1);
        assertThat(registry.onLookup("@ALICE")).isEqualTo(aliceRec1);

        // Bob tries to hijack @alice while Alice's record is unexpired -> rejected!
        byte[] bobCollision = bob.signRecord("@alice", "Mallory", 1L, clock.get() + 60_000L);
        registry.onPublish(bob.peerId, bobCollision);
        assertThat(registry.onLookup("@alice")).isEqualTo(aliceRec1);
        assertThat(registry.rejectedInvalidCount()).isEqualTo(1L);

        // Alice rotates her handle from @alice to @alice_new -> @alice becomes available immediately!
        byte[] aliceRec2 = alice.signRecord("@alice_new", "Alice", 2L, clock.get() + 60_000L);
        registry.onPublish(alice.peerId, aliceRec2);
        assertThat(registry.onLookup("@alice")).isNull();
        assertThat(registry.onLookup("@alice_new")).isEqualTo(aliceRec2);

        // Bob can now claim @alice; once Bob's record expires, @alice resolves to null and can be reclaimed
        byte[] bobValid = bob.signRecord("@alice", "Bob", 2L, clock.get() + 10_000L);
        registry.onPublish(bob.peerId, bobValid);
        assertThat(registry.onLookup("@alice")).isEqualTo(bobValid);

        clock.addAndGet(15_000L);
        assertThat(registry.onLookup("@alice")).isNull();
    }

    private final class TestPeer {
        final byte[] pub;
        final byte[] seed;
        final PeerId peerId;

        TestPeer() throws Exception {
            KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            this.pub = Ed25519RecordKeys.rawPublicKeyFromX509(kp.getPublic().getEncoded());
            this.seed = KeyFactory.getInstance("Ed25519")
                    .getKeySpec(kp.getPrivate(), EdECPrivateKeySpec.class)
                    .getBytes();
            this.peerId = PeerId.of(Ed25519RecordKeys.peerIdFromRawPublicKey(pub));
        }

        byte[] signRecord(String handle, String displayName, long seq, long expiresAt) {
            DiscoveryRecord rec = new DiscoveryRecord(
                    List.of("/ip4/203.0.113.5/tcp/9300/p2p/" + peerId.value()),
                    new byte[]{1, 2, 3, 4},
                    "/ip4/198.51.100.1/tcp/9100/p2p/12D3KooWRelay",
                    expiresAt,
                    seq,
                    clock.get());
            return DiscoveryRecordCodec.encodeSigned(
                    rec, pub, seed, DiscoveryHandles.buildExtensions(handle, displayName));
        }
    }
}
