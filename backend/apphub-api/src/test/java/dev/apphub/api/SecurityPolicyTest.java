package dev.apphub.api;

import dev.apphub.api.identity.CreateUserRequest;
import dev.apphub.api.security.AppPrincipal;
import dev.apphub.api.security.LoginRateLimiter;
import dev.apphub.api.security.PasswordPolicy;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityPolicyTest {
    @Test
    void boundedRateLimitExpiresEntriesWithoutEvictingActiveLimits() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(2, Duration.ofMinutes(1), 2, clock);
        assertThat(limiter.retryAfter("peer-one")).isZero();
        assertThat(limiter.retryAfter("peer-one")).isZero();
        assertThat(limiter.retryAfter("peer-one")).isEqualTo(60);
        assertThat(limiter.retryAfter("peer-two")).isZero();
        // Saturating the map must not evict peer-one and let it bypass its active limit.
        for (int index = 0; index < 10_000; index++) {
            assertThat(limiter.retryAfter("other-peer-" + index)).isEqualTo(60);
        }
        assertThat(limiter.retryAfter("peer-one")).isEqualTo(60);
        clock.now = clock.now.plusSeconds(61);
        assertThat(limiter.retryAfter("new-peer")).isZero();
        assertThat(limiter.retryAfter("peer-one")).isZero();
    }

    @Test
    void passwordLimitsAreInBytesAndDtosNeverPrintPasswords() {
        assertThat(PasswordPolicy.isValid(null)).isFalse();
        assertThat(PasswordPolicy.isValid("a".repeat(15))).isFalse();
        assertThat(PasswordPolicy.isValid("a".repeat(16))).isTrue();
        assertThat(PasswordPolicy.isValid("a".repeat(72))).isTrue();
        assertThat(PasswordPolicy.isValid("a".repeat(73))).isFalse();
        assertThat(PasswordPolicy.isValid("界".repeat(24))).isTrue();
        assertThat(PasswordPolicy.isValid("界".repeat(25))).isFalse();
        assertThat(PasswordPolicy.isValid("a".repeat(20) + '\0')).isFalse();
        String secret = "do-not-print-this-password";
        assertThat(new CreateUserRequest("test", secret, "Test", "USER").toString()).doesNotContain(secret);
    }

    @Test
    void serializablePrincipalContainsIdentityButNoPasswordOrRoleSnapshot() throws Exception {
        AppPrincipal principal = new AppPrincipal(42L, "alice", 7L);
        assertThat(principal.getSessionVersion()).isEqualTo(7L);
        assertThat(principal.getPassword()).isEmpty();
        assertThat(principal.getAuthorities()).isEmpty();
        try (var bytes = new ByteArrayOutputStream(); var output = new ObjectOutputStream(bytes)) {
            output.writeObject(principal);
            output.flush();
            assertThat(bytes.toString(StandardCharsets.ISO_8859_1)).contains("alice")
                    .doesNotContain("password", "ADMIN", "ROLE_");
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
