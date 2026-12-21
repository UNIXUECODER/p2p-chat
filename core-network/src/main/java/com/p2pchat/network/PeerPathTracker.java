package com.p2pchat.network;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * F-10a: per-peer in-memory direct-path failure backoff and outcome tracking
 * ({@code DIRECT} / {@code RELAYED} / {@code UNREACHABLE}).
 *
 * <p>After a direct dial failure, direct attempts to that peer are skipped until an exponential
 * backoff window elapses (default {@code 30 s -> 2 min -> 10 min} cap). Once the backoff elapses,
 * one probe attempt runs with a shorter probe timeout (default {@code 2 s}); success resets the
 * backoff to zero, failure advances to the next step.
 */
public final class PeerPathTracker {

    public enum PathOutcome {
        DIRECT,
        RELAYED,
        UNREACHABLE
    }

    public record PeerPathStats(
            PathOutcome lastOutcome,
            int consecutiveDirectFailures,
            long nextDirectProbeAtMs,
            long lastUpdatedAtMs) {
    }

    public static final long[] DEFAULT_BACKOFF_STEPS_MS = {30_000L, 120_000L, 600_000L};
    public static final long DEFAULT_PROBE_TIMEOUT_MS = 2_000L;
    public static final int DEFAULT_MAX_TRACKED_PEERS = 4_096;

    private final long[] backoffStepsMs;
    private final long probeTimeoutMs;
    private final int maxTrackedPeers;
    private final LongSupplier clock;
    private final Map<String, PeerPathStats> statsByPeer;

    public PeerPathTracker() {
        this(DEFAULT_BACKOFF_STEPS_MS, DEFAULT_PROBE_TIMEOUT_MS, DEFAULT_MAX_TRACKED_PEERS, System::currentTimeMillis);
    }

    public PeerPathTracker(long[] backoffStepsMs, long probeTimeoutMs, int maxTrackedPeers, LongSupplier clock) {
        if (backoffStepsMs == null || backoffStepsMs.length == 0) {
            throw new IllegalArgumentException("backoffStepsMs must not be empty");
        }
        for (long step : backoffStepsMs) {
            if (step < 0) {
                throw new IllegalArgumentException("backoff steps must be non-negative");
            }
        }
        if (probeTimeoutMs < 1 || maxTrackedPeers < 1) {
            throw new IllegalArgumentException("probeTimeoutMs and maxTrackedPeers must be positive");
        }
        this.backoffStepsMs = Arrays.copyOf(backoffStepsMs, backoffStepsMs.length);
        this.probeTimeoutMs = probeTimeoutMs;
        this.maxTrackedPeers = maxTrackedPeers;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.statsByPeer = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, PeerPathStats> eldest) {
                return size() > PeerPathTracker.this.maxTrackedPeers;
            }
        };
    }

    /** Returns true if a direct dial should be attempted now (either clean or backoff window expired). */
    public synchronized boolean shouldAttemptDirect(String targetPeerId) {
        if (targetPeerId == null || targetPeerId.isBlank()) {
            return true;
        }
        PeerPathStats stats = statsByPeer.get(targetPeerId);
        if (stats == null || stats.consecutiveDirectFailures() == 0) {
            return true;
        }
        return clock.getAsLong() >= stats.nextDirectProbeAtMs();
    }

    /** Timeout to apply when dialing directly: initial timeout on healthy path, shorter probe timeout after failures. */
    public synchronized long directDialTimeoutMillis(String targetPeerId, long initialDirectTimeoutMillis) {
        if (targetPeerId == null || targetPeerId.isBlank()) {
            return initialDirectTimeoutMillis;
        }
        PeerPathStats stats = statsByPeer.get(targetPeerId);
        if (stats == null || stats.consecutiveDirectFailures() == 0) {
            return initialDirectTimeoutMillis;
        }
        return Math.min(initialDirectTimeoutMillis, probeTimeoutMs);
    }

    public synchronized void recordDirectSuccess(String targetPeerId) {
        if (targetPeerId == null || targetPeerId.isBlank()) {
            return;
        }
        statsByPeer.put(targetPeerId, new PeerPathStats(PathOutcome.DIRECT, 0, 0L, clock.getAsLong()));
    }

    public synchronized void recordDirectFailure(String targetPeerId, PathOutcome fallbackOutcome) {
        if (targetPeerId == null || targetPeerId.isBlank()) {
            return;
        }
        long now = clock.getAsLong();
        PeerPathStats previous = statsByPeer.get(targetPeerId);
        int failures = (previous == null ? 0 : previous.consecutiveDirectFailures()) + 1;
        long delayMs = backoffStepsMs[Math.min(failures - 1, backoffStepsMs.length - 1)];
        statsByPeer.put(targetPeerId, new PeerPathStats(fallbackOutcome, failures, now + delayMs, now));
    }

    public synchronized void recordRelayOnly(String targetPeerId, PathOutcome outcome) {
        if (targetPeerId == null || targetPeerId.isBlank()) {
            return;
        }
        long now = clock.getAsLong();
        PeerPathStats previous = statsByPeer.get(targetPeerId);
        int failures = previous == null ? 0 : previous.consecutiveDirectFailures();
        long nextProbe = previous == null ? 0L : previous.nextDirectProbeAtMs();
        statsByPeer.put(targetPeerId, new PeerPathStats(outcome, failures, nextProbe, now));
    }

    public synchronized PeerPathStats statsFor(String targetPeerId) {
        return statsByPeer.get(targetPeerId);
    }

    public synchronized Map<String, PeerPathStats> snapshot() {
        return Map.copyOf(statsByPeer);
    }
}
