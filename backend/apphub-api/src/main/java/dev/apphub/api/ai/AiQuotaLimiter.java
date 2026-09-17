package dev.apphub.api.ai;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Fixed-window per-key admission for AI explanations. One instance guards the user dimension and one the
 * project dimension; both are consulted before anything is derived or sent upstream, and a rejection is a
 * 429 rather than a success-shaped fallback. New keys are rejected when the table is full so an attacker
 * cannot grow memory without bound.
 */
public final class AiQuotaLimiter {
    private final Map<String, Window> windows = new HashMap<>();
    private final int maxRequests;
    private final int maxEntries;
    private final long windowMillis;
    private final Clock clock;

    public AiQuotaLimiter(int maxRequests, Duration window, int maxEntries, Clock clock) {
        if (maxRequests < 1 || maxEntries < 1 || window.toMillis() < 1000) {
            throw new IllegalArgumentException("Invalid AI quota configuration.");
        }
        this.maxRequests = maxRequests;
        this.maxEntries = maxEntries;
        this.windowMillis = window.toMillis();
        this.clock = clock;
    }

    /** Returns retry delay in seconds, or zero when admitted. Reject new keys when full. */
    public synchronized long retryAfter(String key) {
        long now = clock.millis();
        windows.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
        Window window = windows.get(key);
        if (window == null) {
            if (windows.size() >= maxEntries) {
                return Math.max(1, (windowMillis + 999) / 1000);
            }
            window = new Window(now + windowMillis);
            windows.put(key, window);
        }
        if (window.requests >= maxRequests) {
            return Math.max(1, (window.expiresAt - now + 999) / 1000);
        }
        window.requests++;
        return 0;
    }

    private static final class Window {
        private final long expiresAt;
        private int requests;
        private Window(long expiresAt) { this.expiresAt = expiresAt; }
    }
}
