package dev.apphub.api.ai;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * Fixed-window quota semantics: requests beyond the bound are refused with a retry delay and a new window
 * admits again; a full table refuses new keys instead of growing without bound.
 */
class AiQuotaLimiterTest {
    private final MutableClock clock = new MutableClock();

    @Test
    void requestsBeyondTheBoundAreRefusedUntilTheWindowExpires() {
        AiQuotaLimiter limiter = new AiQuotaLimiter(2, Duration.ofSeconds(60), 10, clock);

        assertThat(limiter.retryAfter("user:1")).isZero();
        assertThat(limiter.retryAfter("user:1")).isZero();
        long retryAfter = limiter.retryAfter("user:1");
        assertThat(retryAfter).isBetween(1L, 60L);

        // Another key has its own window.
        assertThat(limiter.retryAfter("user:2")).isZero();

        clock.advance(Duration.ofSeconds(61));
        assertThat(limiter.retryAfter("user:1")).isZero();
    }

    @Test
    void aFullTableRefusesNewKeysWithoutGrowing() {
        AiQuotaLimiter limiter = new AiQuotaLimiter(5, Duration.ofSeconds(60), 2, clock);

        assertThat(limiter.retryAfter("a")).isZero();
        assertThat(limiter.retryAfter("b")).isZero();
        assertThat(limiter.retryAfter("c")).isPositive();

        clock.advance(Duration.ofSeconds(61));
        assertThat(limiter.retryAfter("c")).isZero();
    }

    @Test
    void invalidConfigurationIsRefusedAtConstruction() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AiQuotaLimiter(0, Duration.ofSeconds(60), 10, clock));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AiQuotaLimiter(1, Duration.ofMillis(500), 10, clock));
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-09-15T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }
    }
}
