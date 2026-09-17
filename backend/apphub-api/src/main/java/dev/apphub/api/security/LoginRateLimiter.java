package dev.apphub.api.security;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Fixed windows by direct peer address; forwarding headers are deliberately ignored. */
public final class LoginRateLimiter {
    private final Map<String, Window> windows = new HashMap<>();
    private final int maxAttempts;
    private final int maxEntries;
    private final long windowMillis;
    private final Clock clock;

    public LoginRateLimiter(int maxAttempts, Duration window, int maxEntries, Clock clock) {
        if (maxAttempts < 1 || maxEntries < 1 || window.toMillis() < 1000) {
            throw new IllegalArgumentException("Invalid login rate limit configuration.");
        }
        this.maxAttempts = maxAttempts;
        this.maxEntries = maxEntries;
        this.windowMillis = window.toMillis();
        this.clock = clock;
    }

    /** Returns retry delay in seconds, or zero when admitted. Reject new keys when full. */
    public synchronized long retryAfter(String peer) {
        long now = clock.millis();
        windows.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
        Window window = windows.get(peer);
        if (window == null) {
            if (windows.size() >= maxEntries) {
                return Math.max(1, (windowMillis + 999) / 1000);
            }
            window = new Window(now + windowMillis);
            windows.put(peer, window);
        }
        if (window.attempts >= maxAttempts) {
            return Math.max(1, (window.expiresAt - now + 999) / 1000);
        }
        window.attempts++;
        return 0;
    }

    private static final class Window {
        private final long expiresAt;
        private int attempts;
        private Window(long expiresAt) { this.expiresAt = expiresAt; }
    }
}
