package com.p2pchat.daemon.session;

import com.p2pchat.messaging.HlcTimestamp;
import com.p2pchat.messaging.wire.DeliveryReceiptPayload;
import com.p2pchat.messaging.wire.ReadReceiptPayload;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.DeviceId;
import com.p2pchat.model.PeerId;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.DeliveryState;
import com.p2pchat.storage.model.Message;
import com.p2pchat.storage.model.Pagination;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-4 "done when", one test per clause: a crafted receipt naming another conversation changes
 * nothing; a receipt for someone else's message is ignored; DELIVERED never overwrites READ; READ
 * produces an event. Real SQLite, no libsignal/jvm-libp2p needed (see {@link ReceiptProcessor}).
 */
class ReceiptProcessorTest {

    // A read receipt's watermark is the HLC of the last of THIS node's messages the peer has read,
    // so in real traffic it carries this node's id -- the fixtures below do the same. (Storage
    // compares the whole HLC string, node id included, as the tie-break.)

    private static final String UUID_1 = "a1a1a1a1-0000-4000-8000-000000000001";
    private static final String UUID_2 = "a1a1a1a1-0000-4000-8000-000000000002";

    private final PeerId me = PeerId.of("12D3KooWMe");
    private final PeerId bob = PeerId.of("12D3KooWBob");
    private final PeerId mallory = PeerId.of("12D3KooWMallory");

    private SqliteDatabase database;
    private SqliteStorageService storage;
    private ReceiptProcessor processor;
    private final List<String> events = new ArrayList<>();

    @BeforeEach
    void setUp(@TempDir Path tempDir) {
        database = SqliteDatabase.openOrCreate(tempDir);
        storage = new SqliteStorageService(database);
        processor = new ReceiptProcessor(storage, me, (id, state) -> events.add(id + ":" + state));
    }

    @AfterEach
    void tearDown() throws Exception {
        database.close();
    }

    private String conversationWith(PeerId other) {
        String id = ConversationIds.direct(me, other);
        storage.saveConversation(new Conversation(id, ConversationType.DIRECT, other.value(), 1));
        return id;
    }

    private void seed(String messageId, String conversationId, PeerId author, long hlcMillis, DeliveryState state) {
        storage.saveMessage(new Message(messageId, conversationId, author, DeviceId.DEFAULT,
                new HlcTimestamp(hlcMillis, 0, author.value()).toString(), "text/plain", "x".getBytes(), state, 1));
    }

    private DeliveryState stateOf(String conversationId, String messageId) {
        return storage.queryMessages(conversationId, new Pagination(null, 50)).stream()
                .filter(m -> m.messageId().equals(messageId)).findFirst().orElseThrow().state();
    }

    @Test
    void aLegitimateDeliveryReceiptMarksDeliveredAndEmitsOneEvent() {
        String conv = conversationWith(bob);
        seed(UUID_1, conv, me, 1000, DeliveryState.SENT);

        processor.onDeliveryReceipt(bob, new DeliveryReceiptPayload(conv, UUID_1));

        assertThat(stateOf(conv, UUID_1)).isEqualTo(DeliveryState.DELIVERED);
        assertThat(events).containsExactly(UUID_1 + ":DELIVERED");
    }

    @Test
    void aDeliveryReceiptFromSomeoneOutsideTheConversationIsIgnored() {
        String convWithBob = conversationWith(bob);
        seed(UUID_1, convWithBob, me, 1000, DeliveryState.SENT);

        // Mallory knows the message id (or guesses) and claims it was delivered.
        processor.onDeliveryReceipt(mallory, new DeliveryReceiptPayload(convWithBob, UUID_1));

        assertThat(stateOf(convWithBob, UUID_1)).isEqualTo(DeliveryState.SENT);
        assertThat(events).isEmpty();
    }

    @Test
    void aDeliveryReceiptForAMessageThisNodeDidNotSendIsIgnored() {
        String conv = conversationWith(bob);
        seed(UUID_1, conv, bob, 1000, DeliveryState.DELIVERED); // Bob's own message, received by me
        storage.updateDeliveryState(UUID_1, DeliveryState.SENDING); // no-op (monotonic); documents intent

        processor.onDeliveryReceipt(bob, new DeliveryReceiptPayload(conv, UUID_1));

        assertThat(events).isEmpty();
    }

    @Test
    void aDeliveryReceiptForAnUnknownMessageIsIgnoredWithoutThrowing() {
        conversationWith(bob);

        processor.onDeliveryReceipt(bob, new DeliveryReceiptPayload("direct-x-y", UUID_1));

        assertThat(events).isEmpty();
    }

    @Test
    void deliveredNeverOverwritesReadAndAnnouncesNothing() {
        String conv = conversationWith(bob);
        seed(UUID_1, conv, me, 1000, DeliveryState.READ);

        processor.onDeliveryReceipt(bob, new DeliveryReceiptPayload(conv, UUID_1)); // late, out of order

        assertThat(stateOf(conv, UUID_1)).isEqualTo(DeliveryState.READ);
        assertThat(events).isEmpty(); // the UI must never be told DELIVERED about a READ message
    }

    @Test
    void aReadReceiptMarksReadAndEmitsAnEventPerChangedMessage() {
        String conv = conversationWith(bob);
        seed(UUID_1, conv, me, 1000, DeliveryState.DELIVERED);
        seed(UUID_2, conv, me, 2000, DeliveryState.DELIVERED);

        processor.onReadReceipt(bob, new ReadReceiptPayload(conv, new HlcTimestamp(2000, 0, me.value())));

        assertThat(stateOf(conv, UUID_1)).isEqualTo(DeliveryState.READ);
        assertThat(stateOf(conv, UUID_2)).isEqualTo(DeliveryState.READ);
        assertThat(events).containsExactly(UUID_1 + ":READ", UUID_2 + ":READ");
    }

    @Test
    void aReadReceiptIsIdempotentAndDoesNotReannounce() {
        String conv = conversationWith(bob);
        seed(UUID_1, conv, me, 1000, DeliveryState.DELIVERED);
        ReadReceiptPayload read = new ReadReceiptPayload(conv, new HlcTimestamp(1000, 0, me.value()));

        processor.onReadReceipt(bob, read);
        processor.onReadReceipt(bob, read);

        assertThat(events).containsExactly(UUID_1 + ":READ");
    }

    @Test
    void aCraftedReadReceiptNamingAnotherConversationChangesNothing() {
        String convWithBob = conversationWith(bob);
        String convWithCarol = conversationWith(PeerId.of("12D3KooWCarol"));
        seed(UUID_1, convWithCarol, me, 1000, DeliveryState.DELIVERED);

        // Bob (authenticated) claims to have read my messages to Carol.
        processor.onReadReceipt(bob, new ReadReceiptPayload(convWithCarol, new HlcTimestamp(9999, 0, bob.value())));

        assertThat(stateOf(convWithCarol, UUID_1)).isEqualTo(DeliveryState.DELIVERED);
        assertThat(events).isEmpty();
        assertThat(convWithBob).isNotEqualTo(convWithCarol);
    }

    @Test
    void aReadReceiptOnlyTouchesThisNodesOwnMessages() {
        String conv = conversationWith(bob);
        seed(UUID_1, conv, bob, 1000, DeliveryState.DELIVERED); // Bob's own message to me

        processor.onReadReceipt(bob, new ReadReceiptPayload(conv, new HlcTimestamp(5000, 0, bob.value())));

        assertThat(stateOf(conv, UUID_1)).isEqualTo(DeliveryState.DELIVERED);
        assertThat(events).isEmpty();
    }
}
