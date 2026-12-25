package com.p2pchat.daemon.discovery;

import com.p2pchat.network.DiscoveryLookupResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * A-4d: bounded cache of {@link DiscoveryClient} instances keyed by discovery server multiaddr.
 * Allows lookups honoring an invite code's {@code d} field without dialing per call while
 * bounding open discovery controllers and closing idle streams cleanly.
 */
public final class DiscoveryClientPool implements AutoCloseable {

    public static final int DEFAULT_MAX_CLIENTS = 64;

    private final DiscoveryClient.Connector connector;
    private final Duration dialTimeout;
    private final Duration responseTimeout;
    private final Duration idleTimeout;
    private final int maxClients;
    private final Map<String, DiscoveryClient> clients = new LinkedHashMap<>(16, 0.75f, true);
    private boolean closed;

    public DiscoveryClientPool(DiscoveryClient.Connector connector, Duration dialTimeout, Duration responseTimeout) {
        this(connector, dialTimeout, responseTimeout, DiscoveryClient.DEFAULT_IDLE_TIMEOUT, DEFAULT_MAX_CLIENTS);
    }

    public DiscoveryClientPool(DiscoveryClient.Connector connector, Duration dialTimeout, Duration responseTimeout,
                               Duration idleTimeout, int maxClients) {
        this.connector = Objects.requireNonNull(connector, "connector must not be null");
        this.dialTimeout = Objects.requireNonNull(dialTimeout, "dialTimeout must not be null");
        this.responseTimeout = Objects.requireNonNull(responseTimeout, "responseTimeout must not be null");
        this.idleTimeout = idleTimeout;
        if (maxClients < 1) {
            throw new IllegalArgumentException("maxClients must be positive");
        }
        this.maxClients = maxClients;
    }

    public CompletableFuture<DiscoveryLookupResult> lookup(String discoveryAddress, String targetPeerId) {
        if (discoveryAddress == null || discoveryAddress.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("no discovery server configured"));
        }
        return clientFor(discoveryAddress.trim()).lookup(targetPeerId);
    }

    public CompletableFuture<Void> publish(String discoveryAddress, byte[] signedRecord) {
        if (discoveryAddress == null || discoveryAddress.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("no discovery server configured"));
        }
        return clientFor(discoveryAddress.trim()).publish(signedRecord);
    }

    public CompletableFuture<Void> publishAndVerify(String discoveryAddress, byte[] signedRecord) {
        if (discoveryAddress == null || discoveryAddress.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("no discovery server configured"));
        }
        return clientFor(discoveryAddress.trim()).publishAndVerify(signedRecord);
    }

    int cachedClientCount() {
        synchronized (this) {
            return clients.size();
        }
    }

    private DiscoveryClient clientFor(String discoveryAddress) {
        List<DiscoveryClient> evicted = null;
        DiscoveryClient selected;
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("DiscoveryClientPool is closed");
            }
            selected = clients.get(discoveryAddress);
            if (selected == null) {
                selected = new DiscoveryClient(discoveryAddress, connector, dialTimeout, responseTimeout, idleTimeout);
                clients.put(discoveryAddress, selected);
                while (clients.size() > maxClients) {
                    Iterator<Map.Entry<String, DiscoveryClient>> it = clients.entrySet().iterator();
                    if (!it.hasNext()) {
                        break;
                    }
                    Map.Entry<String, DiscoveryClient> oldest = it.next();
                    it.remove();
                    if (evicted == null) {
                        evicted = new ArrayList<>(1);
                    }
                    evicted.add(oldest.getValue());
                }
            }
        }
        if (evicted != null) {
            for (DiscoveryClient client : evicted) {
                client.close();
            }
        }
        return selected;
    }

    @Override
    public void close() {
        List<DiscoveryClient> toClose;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = new ArrayList<>(clients.values());
            clients.clear();
        }
        for (DiscoveryClient client : toClose) {
            client.close();
        }
    }
}
