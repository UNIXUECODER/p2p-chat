package com.p2pchat.daemon.discovery;

import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A-4d: {@link DiscoveryPublisher} publishes, refreshes, retries, and never loses a request. */
class DiscoveryPublisherTest {

    private DiscoveryClient client;
    private DiscoveryPublisher publisher;

    @AfterEach
    void tearDown() {
        if (publisher != null) {
            publisher.close();
        }
        if (client != null) {
            client.close();
        }
    }

    /** Counts publishes; the first {@code failFirst} dials throw; optionally blocks the first publish. */
    private static final class Harness implements DiscoveryClient.Connector, DiscoveryController {
        final AtomicInteger dials = new AtomicInteger();
        final AtomicInteger publishes = new AtomicInteger();
        volatile int failFirst = 0;
        volatile CountDownLatch blockFirstPublish;

        @Override
        public DiscoveryController connect(String address) throws Exception {
            if (dials.incrementAndGet() <= failFirst) {
                throw new java.io.IOException("relay unreachable");
            }
            return this;
        }

        @Override
        public void publish(byte[] payload) {
            CountDownLatch gate = blockFirstPublish;
            if (gate != null && publishes.get() == 0) {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            publishes.incrementAndGet();
        }

        @Override
        public CompletableFuture<DiscoveryLookupResult> lookup(String targetPeerId) {
            return CompletableFuture.completedFuture(new DiscoveryLookupResult(false, null));
        }

        @Override
        public void close() {
        }
    }

    private DiscoveryPublisher newPublisher(Harness harness, Duration refresh) {
        client = new DiscoveryClient("/ip4/127.0.0.1/tcp/9100/p2p/relay", harness,
                Duration.ofMillis(500), Duration.ofMillis(500));
        publisher = new DiscoveryPublisher(client, () -> new byte[] {1}, refresh,
                Duration.ofMillis(20), Duration.ofMillis(100), message -> { });
        return publisher;
    }

    @Test
    void publishesAtStartAndThenOnTheRefreshTimer() throws Exception {
        Harness harness = new Harness();
        newPublisher(harness, Duration.ofMillis(60)).start();

        waitUntil(() -> harness.publishes.get() >= 3, Duration.ofSeconds(5));

        assertThat(publisher.lastSuccessMillis() > 0).isTrue();
        assertThat(publisher.lastError()).isNull();
    }

    @Test
    void retriesWithBackoffUntilTheRelayIsReachable() throws Exception {
        Harness harness = new Harness();
        harness.failFirst = 3;
        newPublisher(harness, Duration.ofHours(1)).start();

        waitUntil(() -> harness.publishes.get() == 1, Duration.ofSeconds(5));

        assertThat(harness.dials.get()).isEqualTo(4);
        assertThat(publisher.lastError()).isNull();
    }

    @Test
    void reportsTheLastErrorWhileTheRelayIsDown() throws Exception {
        Harness harness = new Harness();
        harness.failFirst = Integer.MAX_VALUE;
        newPublisher(harness, Duration.ofHours(1)).start();

        waitUntil(() -> publisher.lastError() != null, Duration.ofSeconds(5));

        assertThat(publisher.lastError()).contains("relay unreachable");
        assertThat(publisher.lastSuccessMillis()).isEqualTo(0L);
    }

    @Test
    void requestPublishPublishesNowInsteadOfWaitingForTheRefresh() throws Exception {
        Harness harness = new Harness();
        newPublisher(harness, Duration.ofHours(1)).start();
        waitUntil(() -> harness.publishes.get() == 1, Duration.ofSeconds(5));

        publisher.requestPublish();

        waitUntil(() -> harness.publishes.get() == 2, Duration.ofSeconds(5));
    }

    @Test
    void aRequestMadeWhileAPublishIsRunningIsNotLost() throws Exception {
        Harness harness = new Harness();
        harness.blockFirstPublish = new CountDownLatch(1);
        newPublisher(harness, Duration.ofHours(1)).start();
        waitUntil(() -> harness.dials.get() == 1, Duration.ofSeconds(5)); // first publish is now blocked

        publisher.requestPublish();          // arrives mid-publish
        harness.blockFirstPublish.countDown();

        waitUntil(() -> harness.publishes.get() == 2, Duration.ofSeconds(5));
    }

    @Test
    void closeStopsFurtherPublishing() throws Exception {
        Harness harness = new Harness();
        newPublisher(harness, Duration.ofMillis(40)).start();
        waitUntil(() -> harness.publishes.get() >= 1, Duration.ofSeconds(5));

        publisher.close();
        Thread.sleep(100);
        int afterClose = harness.publishes.get();
        Thread.sleep(200);

        assertThat(harness.publishes.get()).isEqualTo(afterClose);
    }

    @Test
    void publishNowCompletesOnSuccessAndPropagatesFailure() throws Exception {
        Harness harness = new Harness();
        newPublisher(harness, Duration.ofHours(1));

        publisher.publishNow().get(5, TimeUnit.SECONDS);
        assertThat(harness.publishes.get()).isEqualTo(1);
        assertThat(publisher.lastError()).isNull();

        harness.failFirst = Integer.MAX_VALUE;
        assertThatThrownBy(() -> publisher.publishNow().get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasRootCauseInstanceOf(java.io.IOException.class)
                .hasMessageContaining("relay unreachable");
        assertThat(publisher.lastError()).contains("relay unreachable");
    }

    private static void waitUntil(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).as("condition met within " + timeout).isTrue();
    }
}
