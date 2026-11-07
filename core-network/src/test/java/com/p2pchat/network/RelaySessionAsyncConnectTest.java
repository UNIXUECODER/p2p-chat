package com.p2pchat.network;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pre-m6h-hardening-plan.md, A-4c: {@link RelaySession#connectAsync()} must return immediately
 * even when the relay dial never completes, and must keep retrying in the background until it does.
 */
class RelaySessionAsyncConnectTest {

    private final FakeRelayNetwork network = new FakeRelayNetwork();
    private RelaySession session;

    @AfterEach
    void tearDown() {
        if (session != null) {
            session.close();
        }
    }

    @Test
    void connectAsyncReturnsImmediatelyWhileTheDialIsBlocked() throws InterruptedException {
        CountDownLatch blackHole = new CountDownLatch(1);
        network.blockConnectsUntil(blackHole);
        session = newSession();

        long start = System.nanoTime();
        session.connectAsync();
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(elapsedMillis < 500).as("connectAsync returned in " + elapsedMillis + " ms").isTrue();
        assertThat(session.isConnected()).isFalse();

        blackHole.countDown(); // the relay "appears"
        waitUntil(session::isConnected, Duration.ofSeconds(3));
    }

    @Test
    void connectAsyncKeepsRetryingInTheBackgroundUntilTheRelayAppears() throws InterruptedException {
        network.failNextConnectAttempts(3);
        session = newSession();

        session.connectAsync();

        waitUntil(session::isConnected, Duration.ofSeconds(5));
        assertThat(network.connectAttempts()).isEqualTo(4);
    }

    @Test
    void connectAsyncIsIdempotent() throws InterruptedException {
        session = newSession();

        session.connectAsync();
        session.connectAsync();
        session.connect(); // mutually exclusive: first call wins

        waitUntil(session::isConnected, Duration.ofSeconds(3));
        assertThat(network.connectAttempts()).isEqualTo(1);
    }

    @Test
    void closingBeforeTheFirstAttemptRunsDoesNotThrow() {
        session = newSession();
        session.close();

        session.connectAsync(); // must be a quiet no-op

        assertThat(session.isConnected()).isFalse();
    }

    private RelaySession newSession() {
        return new RelaySession(network, "/ip4/127.0.0.1/tcp/9999/p2p/relay", null, null,
                Duration.ofMillis(20), Duration.ofMillis(200), Duration.ofMillis(150), Duration.ofMillis(60));
    }

    private static void waitUntil(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).as("condition met within " + timeout).isTrue();
    }
}
