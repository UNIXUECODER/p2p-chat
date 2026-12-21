package com.p2pchat.daemon.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.classic.Level;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.core.status.Status;
import com.p2pchat.daemon.DaemonMain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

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

    @Test
    void loadsProductionAndTestLogbackXmlWithoutWarningsOrParserErrors(@TempDir Path tempDir) throws Exception {
        String previousLogDir = System.getProperty("p2pchat.logDir");
        System.setProperty("p2pchat.logDir", tempDir.toString());
        try {
            for (String resource : List.of("/logback.xml", "/logback-test.xml")) {
                URL url = DaemonMain.class.getResource(resource);
                assertThat(url).as("resource %s must exist", resource).isNotNull();

                LoggerContext ctx = new LoggerContext();
                try {
                    JoranConfigurator configurator = new JoranConfigurator();
                    configurator.setContext(ctx);
                    ctx.reset();
                    ctx.setMDCAdapter(new LogbackMDCAdapter());
                    configurator.doConfigure(url);
                    ctx.start();

                    List<Status> problems = ctx.getStatusManager().getCopyOfStatusList().stream()
                            .filter(s -> s.getLevel() >= Status.WARN)
                            .toList();
                    assertThat(problems)
                            .as("Logback warnings/errors for %s: %s", resource, problems)
                            .isEmpty();

                    Logger root = ctx.getLogger(Logger.ROOT_LOGGER_NAME);
                    OutputStreamAppender<?> console = (OutputStreamAppender<?>) root.getAppender("CONSOLE");
                    PatternLayoutEncoder encoder = (PatternLayoutEncoder) console.getEncoder();
                    Logger daemonLogger = ctx.getLogger("com.p2pchat.daemon.DaemonMain");
                    LoggingEvent event = new LoggingEvent(
                            Logger.FQCN,
                            daemonLogger,
                            Level.INFO,
                            "RPC: ws://127.0.0.1:9411/v1?token=secret123",
                            null,
                            null);
                    String formatted = encoder.getLayout().doLayout(event);
                    assertThat(formatted)
                            .as("formatted console line for %s", resource)
                            .contains("?token=[REDACTED]")
                            .doesNotContain("secret123")
                            .doesNotContain("PARSER_ERROR");

                    if ("/logback.xml".equals(resource)) {
                        OutputStreamAppender<?> fileAppender = (OutputStreamAppender<?>) root.getAppender("FILE");
                        assertThat(fileAppender).as("FILE appender must be attached").isNotNull();
                        assertThat(daemonLogger.isInfoEnabled()).as("DaemonMain INFO must be enabled").isTrue();
                        daemonLogger.info("RPC: ws://127.0.0.1:9411/v1?token=secret123");
                        assertThat(ctx.getStatusManager().getCopyOfStatusList().stream()
                                .filter(s -> s.getLevel() >= Status.WARN).toList())
                                .as("Logback warnings/errors after logging")
                                .isEmpty();
                    }
                } finally {
                    ctx.stop();
                }
            }

            Path logFile = tempDir.resolve("node-daemon.log");
            assertThat(Files.exists(logFile)).isTrue();
            String fileText = Files.readString(logFile, StandardCharsets.UTF_8);
            assertThat(fileText)
                    .contains("?token=[REDACTED]")
                    .doesNotContain("secret123")
                    .doesNotContain("PARSER_ERROR");
        } finally {
            if (previousLogDir == null) {
                System.clearProperty("p2pchat.logDir");
            } else {
                System.setProperty("p2pchat.logDir", previousLogDir);
            }
        }
    }
}
