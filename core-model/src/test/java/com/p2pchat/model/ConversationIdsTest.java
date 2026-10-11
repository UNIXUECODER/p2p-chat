package com.p2pchat.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConversationIdsTest {

    @Test
    void isSymmetricSoBothPartiesDeriveTheSameId() {
        assertThat(ConversationIds.direct("alice", "bob")).isEqualTo(ConversationIds.direct("bob", "alice"));
    }

    @Test
    void keepsTheExistingOnDiskFormat() {
        // Existing databases already contain ids in exactly this shape; changing it would orphan them.
        assertThat(ConversationIds.direct("12D3KooWOwn", "12D3KooWSender"))
                .isEqualTo("direct-12D3KooWOwn-12D3KooWSender");
        assertThat(ConversationIds.direct("b", "a")).isEqualTo("direct-a-b");
    }

    @Test
    void peerIdOverloadMatchesTheStringOverload() {
        assertThat(ConversationIds.direct(PeerId.of("x"), PeerId.of("y"))).isEqualTo("direct-x-y");
    }

    @Test
    void aConversationWithYourselfIsStillWellFormed() {
        assertThat(ConversationIds.direct("a", "a")).isEqualTo("direct-a-a");
    }

    @Test
    void rejectsNull() {
        assertThatThrownBy(() -> ConversationIds.direct((String) null, "b")).isInstanceOf(NullPointerException.class);
    }
}
