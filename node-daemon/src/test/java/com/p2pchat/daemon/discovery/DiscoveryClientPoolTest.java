package com.p2pchat.daemon.discovery;

import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A-4d: {@link DiscoveryClientPool} caches per discovery address and closes evicted/closed clients cleanly. */
class DiscoveryClientPoolTest {

    private DiscoveryClientPool pool;

    @AfterEach
    void tearDown() {
        if (pool != null) {
            pool.close();
        }
    }

    private static final class TrackingController implements DiscoveryController {
        final AtomicInteger closes = new AtomicInteger();
        final String marker;

        TrackingController(String marker) {
            this.marker = marker;
        }

        @Override
        public void publish(byte[] payload) {
        }

        @Override
        public CompletableFuture<DiscoveryLookupResult> lookup(String targetPeerId) {
            return CompletableFuture.completedFuture(new DiscoveryLookupResult(true, marker.getBytes()));
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    @Test
    void cachesPerAddressEvictsLeastRecentlyUsedAndClosesOnPoolShutdown() throws Exception {
        Map<String, TrackingController> controllers = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> dials = new ConcurrentHashMap<>();
        pool = new DiscoveryClientPool(addr -> {
            dials.computeIfAbsent(addr, k -> new AtomicInteger()).incrementAndGet();
            return controllers.computeIfAbsent(addr, TrackingController::new);
        }, Duration.ofMillis(300), Duration.ofMillis(300), Duration.ofMinutes(1), 2);

        String d1 = "/ip4/10.0.0.1/tcp/9100/p2p/12D3KooWD1";
        String d2 = "/ip4/10.0.0.2/tcp/9100/p2p/12D3KooWD2";
        String d3 = "/ip4/10.0.0.3/tcp/9100/p2p/12D3KooWD3";

        assertThat(new String(pool.lookup(d1, "p").get(5, TimeUnit.SECONDS).payload())).isEqualTo(d1);
        assertThat(new String(pool.lookup(d1, "p").get(5, TimeUnit.SECONDS).payload())).isEqualTo(d1);
        assertThat(dials.get(d1).get()).isEqualTo(1);

        assertThat(new String(pool.lookup(d2, "p").get(5, TimeUnit.SECONDS).payload())).isEqualTo(d2);
        // Touch d1 again so d2 becomes least-recently-used before inserting d3.
        assertThat(new String(pool.lookup(d1, "p").get(5, TimeUnit.SECONDS).payload())).isEqualTo(d1);
        assertThat(pool.cachedClientCount()).isEqualTo(2);

        assertThat(new String(pool.lookup(d3, "p").get(5, TimeUnit.SECONDS).payload())).isEqualTo(d3);
        assertThat(pool.cachedClientCount()).isEqualTo(2);
        assertThat(controllers.get(d2).closes.get()).isEqualTo(1);
        assertThat(controllers.get(d1).closes.get()).isZero();
        assertThat(controllers.get(d3).closes.get()).isZero();

        pool.close();
        assertThat(controllers.get(d1).closes.get()).isEqualTo(1);
        assertThat(controllers.get(d3).closes.get()).isEqualTo(1);
    }

    @Test
    void missingDiscoveryAddressFailsFastWithoutDialing() {
        AtomicInteger dials = new AtomicInteger();
        pool = new DiscoveryClientPool(addr -> {
            dials.incrementAndGet();
            return new TrackingController(addr);
        }, Duration.ofMillis(300), Duration.ofMillis(300));

        assertThatThrownBy(() -> pool.lookup(null, "peer").get(2, TimeUnit.SECONDS))
                .hasMessageContaining("no discovery server configured");
        assertThat(dials.get()).isZero();
    }
}
