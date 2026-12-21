package com.p2pchat.storage.model;

import java.util.List;
import java.util.Objects;

/**
 * F-11c: one ascending page of conversation history returned by reverse-cursor paging, plus an
 * opaque {@code nextBefore} cursor pointing to older messages when more exist.
 */
public record MessageHistoryPage(List<Message> messages, String nextBefore) {

    public MessageHistoryPage {
        Objects.requireNonNull(messages, "messages must not be null");
        messages = List.copyOf(messages);
    }
}
