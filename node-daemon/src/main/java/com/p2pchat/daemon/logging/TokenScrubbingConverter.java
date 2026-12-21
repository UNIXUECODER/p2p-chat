package com.p2pchat.daemon.logging;

import ch.qos.logback.classic.pattern.ClassicConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

import java.util.regex.Pattern;

/**
 * F-11d / D-6: Logback message converter that redacts RPC authentication tokens carried in URL
 * query strings ({@code ?token=...} / {@code &token=...}) and {@code Authorization: Bearer ...}
 * headers before any log line hits console or rolling log files.
 */
public final class TokenScrubbingConverter extends ClassicConverter {

    private static final Pattern QUERY_TOKEN_PATTERN =
            Pattern.compile("([?&]token=)[^&\\s\"'\\]\\)]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern BEARER_PATTERN =
            Pattern.compile("(Bearer\\s+)[A-Za-z0-9._~+/=-]+", Pattern.CASE_INSENSITIVE);

    public static String scrub(String message) {
        if (message == null || message.isEmpty()) {
            return message;
        }
        String scrubbed = QUERY_TOKEN_PATTERN.matcher(message).replaceAll("$1[REDACTED]");
        return BEARER_PATTERN.matcher(scrubbed).replaceAll("$1[REDACTED]");
    }

    @Override
    public String convert(ILoggingEvent event) {
        return scrub(event.getFormattedMessage());
    }
}
