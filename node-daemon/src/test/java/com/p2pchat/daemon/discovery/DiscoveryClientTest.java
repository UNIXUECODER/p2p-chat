package com.p2pchat.daemon.discovery;

import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** A-4d: {@link DiscoveryClient} reuses, bounds, serializes and recovers. */
class DiscoveryClientTest {

    private static final DiscoveryLookupResult FOUND = new DiscoveryLookupResult(true, new byte[] {1, 2, 3});

    private DiscoveryClient client;

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.close();
        }
    }

    /** Programmable controller: each lookup is answered by {@code lookupBehavior}. */
    private static final class FakeController implements DiscoveryController {
        final List<byte[]> published = new CopyOnWriteArrayList<>();
        final AtomicInteger lookups = new AtomicInteger();
        final AtomicInteger concurrent = new AtomicInteger();
        final AtomicInteger maxConcurrent = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        volatile boolean throwOnPublish = false;
        volatile java.util.function.Supplier<CompletableFuture<DiscoveryLookupResult>> lookupBehavior =
                () -> CompletableFuture.completedFuture(FOUND);

        @Override
        public void publish(byte[] payload) {
            if (throwOnPublish) {
                throw new RuntimeException("publish boom");
            }
            published.add(payload);
        }

        @Override
        public CompletableFuture<DiscoveryLookupResult> lookup(String targetPeerId) {
            lookups.incrementAndGet();
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            try {
                return lookupBehavior.get();
            } finally {
                concurrent.decrementAndGet();
            }
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    private DiscoveryClient newClient(DiscoveryClient.Connector connector) {
        client = new DiscoveryClient("/ip4/127.0.0.1/tcp/9100/p2p/relay", connector,
                Duration.ofMillis(300), Duration.ofMillis(300));
        return client;
    }

    private static Throwable failureOf(CompletableFuture<?> future) throws Exception {
        try {
            future.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return e.getCause();
        }
        throw new AssertionError("expected the future to fail");
    }

    @Test
    void lookupsReuseOneDialedController() throws Exception {
        AtomicInteger connects = new AtomicInteger();
        FakeController controller = new FakeController();
        newClient(address -> {
            connects.incrementAndGet();
            return controller;
        });

        for (int i = 0; i < 3; i++) {
            assertThat(client.lookup("peer").get(5, TimeUnit.SECONDS).found()).isTrue();
        }

        assertThat(connects.get()).isEqualTo(1);
        assertThat(controller.lookups.get()).isEqualTo(3);
    }

    @Test
    void aFailingCachedControllerIsReplacedAndTheLookupRetriedOnce() throws Exception {
        AtomicInteger connects = new AtomicInteger();
        FakeController stale = new FakeController();
        FakeController healthy = new FakeController();
        newClient(address -> connects.incrementAndGet() == 1 ? stale : healthy);

        client.lookup("peer").get(5, TimeUnit.SECONDS); // caches `stale`
        stale.lookupBehavior = () -> CompletableFuture.failedFuture(new java.io.IOException("stream closed"));

        DiscoveryLookupResult result = client.lookup("peer").get(5, TimeUnit.SECONDS);

        assertThat(result.found()).isTrue();
        assertThat(connects.get()).isEqualTo(2);
        assertThat(healthy.lookups.get()).isEqualTo(1);
    }

    @Test
    void aFreshDialThatFailsIsNotRetriedInALoop() throws Exception {
        AtomicInteger connects = new AtomicInteger();
        newClient(address -> {
            connects.incrementAndGet();
            throw new java.io.IOException("connection refused");
        });

        Throwable failure = failureOf(client.lookup("peer"));

        assertThat(failure.getMessage()).contains("connection refused");
        assertThat(connects.get()).isEqualTo(1);
    }

    @Test
    void aHungDialIsAbandonedAfterTheDialTimeout() throws Exception {
        CountDownLatch neverOpens = new CountDownLatch(1);
        newClient(address -> {
            neverOpens.await();
            return new FakeController();
        });

        long start = System.nanoTime();
        Throwable failure = failureOf(client.lookup("peer"));
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(failure.getMessage()).contains("could not reach discovery server");
        assertThat(elapsedMillis < 2000).as("failed after " + elapsedMillis + " ms").isTrue();
    }

    @Test
    void aServerThatNeverAnswersTimesOut() throws Exception {
        FakeController controller = new FakeController();
        controller.lookupBehavior = CompletableFuture::new; // never completes
        newClient(address -> controller);

        Throwable failure = failureOf(client.lookup("peer"));

        assertThat(failure.getMessage()).contains("did not answer");
    }

    @Test
    void publishAlwaysDialsFreshAndDeliversThePayload() throws Exception {
        List<FakeController> made = new ArrayList<>();
        newClient(address -> {
            FakeController controller = new FakeController();
            made.add(controller);
            return controller;
        });

        client.publish(new byte[] {9}).get(5, TimeUnit.SECONDS);
        client.publish(new byte[] {8}).get(5, TimeUnit.SECONDS);

        assertThat(made).hasSize(2);
        assertThat(made.get(0).published).hasSize(1);
        assertThat(made.get(1).published).hasSize(1);
        assertThat(made.get(0).closes.get()).isEqualTo(1);
        assertThat(made.get(1).closes.get()).isEqualTo(1);
    }

    @Test
    void publishClosesFreshControllerOnFailureAndClientCloseClosesCachedController() throws Exception {
        FakeController failingPublish = new FakeController();
        failingPublish.throwOnPublish = true;
        FakeController cachedLookup = new FakeController();
        AtomicInteger connects = new AtomicInteger();
        newClient(address -> connects.incrementAndGet() == 1 ? failingPublish : cachedLookup);

        Throwable failure = failureOf(client.publish(new byte[] {1}));
        assertThat(failure.getMessage()).contains("publish boom");
        assertThat(failingPublish.closes.get()).isEqualTo(1);

        assertThat(client.lookup("peer").get(5, TimeUnit.SECONDS).found()).isTrue();
        assertThat(cachedLookup.closes.get()).isZero();

        client.close();
        assertThat(cachedLookup.closes.get()).isEqualTo(1);
    }

    @Test
    void concurrentLookupsNeverOverlapOnTheController() throws Exception {
        FakeController controller = new FakeController();
        controller.lookupBehavior = () -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return CompletableFuture.completedFuture(FOUND);
        };
        newClient(address -> controller);

        List<CompletableFuture<DiscoveryLookupResult>> all = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            all.add(client.lookup("peer-" + i));
        }
        for (CompletableFuture<DiscoveryLookupResult> future : all) {
            future.get(10, TimeUnit.SECONDS);
        }

        assertThat(controller.lookups.get()).isEqualTo(6);
        assertThat(controller.maxConcurrent.get()).isEqualTo(1);
    }

    @Test
    void idleControllerClosesAfterIdleTimeoutAndNextLookupRedials() throws Exception {
        List<FakeController> made = new ArrayList<>();
        client = new DiscoveryClient("/ip4/127.0.0.1/tcp/9100/p2p/relay", address -> {
            FakeController controller = new FakeController();
            made.add(controller);
            return controller;
        }, Duration.ofMillis(300), Duration.ofMillis(300), Duration.ofMillis(80));

        assertThat(client.lookup("peer-a").get(5, TimeUnit.SECONDS).found()).isTrue();
        assertThat(made).hasSize(1);
        assertThat(made.get(0).closes.get()).isZero();

        long deadline = System.currentTimeMillis() + 3_000L;
        while (made.get(0).closes.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        assertThat(made.get(0).closes.get()).isEqualTo(1);

        assertThat(client.lookup("peer-b").get(5, TimeUnit.SECONDS).found()).isTrue();
        assertThat(made).hasSize(2);
    }
}
