package com.p2pchat.daemon.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-11d / D-6: verifies Logback configuration and {@link TokenScrubbingConverter} scrub RPC tokens
 * from URL query strings and Bearer auth headers before any log output is formatted.
 */
class TokenScrubbingConverterTest {

    @Test
    void scrubsQueryStringTokensAndBearerTokensFromLogEvents() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        PatternLayout layout = new PatternLayout();
        layout.setContext(context);
        layout.getInstanceConverterMap().put("scrubbedMsg", TokenScrubbingConverter.class.getName());
        layout.setPattern("%-5level %scrubbedMsg%n");
        layout.start();

        Logger logger = context.getLogger("com.p2pchat.daemon.logging.TestLogger");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.setContext(context);
        appender.start();
        logger.addAppender(appender);
        try {
            logger.info("Connecting to ws://127.0.0.1:9400/v1?token=super-secret-token-123&foo=bar");
            logger.warn("Auth failure header Authorization: Bearer topSecretJwt99");

            assertThat(appender.list).hasSize(2);
            String first = layout.doLayout(appender.list.get(0));
            String second = layout.doLayout(appender.list.get(1));

            assertThat(first)
                    .contains("ws://127.0.0.1:9400/v1?token=[REDACTED]&foo=bar")
                    .doesNotContain("super-secret-token-123");
            assertThat(second)
                    .contains("Authorization: Bearer [REDACTED]")
                    .doesNotContain("topSecretJwt99");
        } finally {
            logger.detachAppender(appender);
            layout.stop();
        }
    }
}
