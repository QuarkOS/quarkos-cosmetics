package dev.quarkos.cosmetics.gallery.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight per-client fixed-window rate limiter backed by a bounded map.
 */
public final class RateLimiter {
    private static final int DEFAULT_MAX_TRACKED_CLIENTS = 4096;

    private final Clock clock;
    private final int maxRequests;
    private final Duration window;
    private final int maxTrackedClients;
    private final ConcurrentHashMap<String, WindowState> buckets = new ConcurrentHashMap<>();

    public RateLimiter(Clock clock, int maxRequests, Duration window) {
        this(clock, maxRequests, window, DEFAULT_MAX_TRACKED_CLIENTS);
    }

    RateLimiter(Clock clock, int maxRequests, Duration window, int maxTrackedClients) {
        if (maxRequests < 1) {
            throw new IllegalArgumentException("maxRequests must be at least 1");
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("window must be positive");
        }
        if (maxTrackedClients < 1) {
            throw new IllegalArgumentException("maxTrackedClients must be at least 1");
        }
        this.clock = clock;
        this.maxRequests = maxRequests;
        this.window = window;
        this.maxTrackedClients = maxTrackedClients;
    }

    public boolean tryAcquire(String clientKey) {
        String key = (clientKey == null || clientKey.isBlank()) ? "unknown" : clientKey;
        Instant now = clock.instant();
        if (buckets.size() >= maxTrackedClients && !buckets.containsKey(key)) {
            sweep(now);
            if (buckets.size() >= maxTrackedClients) {
                return false;
            }
        }
        boolean[] allowed = new boolean[1];
        buckets.compute(key, (k, state) -> {
            if (state == null || !state.windowEnd.isAfter(now)) {
                allowed[0] = true;
                return new WindowState(now.plus(window), 1);
            }
            if (state.count < maxRequests) {
                state.count++;
                allowed[0] = true;
            }
            return state;
        });
        return allowed[0];
    }

    private void sweep(Instant now) {
        buckets.entrySet().removeIf(entry -> !entry.getValue().windowEnd.isAfter(now));
    }

    private static final class WindowState {
        final Instant windowEnd;
        int count;

        WindowState(Instant windowEnd, int count) {
            this.windowEnd = windowEnd;
            this.count = count;
        }
    }
}
