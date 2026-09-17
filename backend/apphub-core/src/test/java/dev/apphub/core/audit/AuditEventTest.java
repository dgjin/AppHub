package dev.apphub.core.audit;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class AuditEventTest {
    @Test
    void supportsAnonymousEventsAndFutureProjectIdsWithUtcMicroseconds() {
        Instant before = Instant.now().truncatedTo(ChronoUnit.MICROS);
        AuditEvent event = new AuditEvent(null, 42L, "AUTH_LOGIN", "USER", null,
                "FAILURE", "Credentials rejected", "server-trace");

        assertThat(event.getId()).isNull();
        assertThat(event.getActorId()).isNull();
        assertThat(event.getProjectId()).isEqualTo(42L);
        assertThat(event.getAction()).isEqualTo("AUTH_LOGIN");
        assertThat(event.getTargetType()).isEqualTo("USER");
        assertThat(event.getTargetId()).isNull();
        assertThat(event.getOutcome()).isEqualTo("FAILURE");
        assertThat(event.getDetails()).isEqualTo("Credentials rejected");
        assertThat(event.getTraceId()).isEqualTo("server-trace");
        assertThat(event.getCreatedAt()).isBetween(before, Instant.now());
        assertThat(event.getCreatedAt().getNano() % 1000).isZero();
    }

    @Test
    void acceptsMissingDetailsAndTheExactLengthBoundary() {
        assertThat(event(null).getDetails()).isNull();
        assertThat(event("d".repeat(4096)).getDetails()).hasSize(4096);
    }

    @Test
    void rejectsOversizeDetailsRatherThanTruncatingOrEchoingContent() {
        String details = "redacted-audit-detail".repeat(205);
        assertThatIllegalArgumentException().isThrownBy(() -> event(details))
                .withMessage("details must be at most 4096 characters")
                .withMessageNotContaining(details);
    }

    @Test
    void rejectsMissingAndOversizedEventMetadata() {
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditEvent(null, null, " ", "USER", null, "SUCCESS", null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditEvent(null, null, "ACTION", null, null, "SUCCESS", null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditEvent(null, null, "ACTION", "USER", null, "", null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditEvent(null, null, "a".repeat(101), "USER", null, "SUCCESS", null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditEvent(null, null, "ACTION", "t".repeat(101), null, "SUCCESS", null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditEvent(null, null, "ACTION", "USER", "t".repeat(101), "SUCCESS", null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditEvent(null, null, "ACTION", "USER", null, "o".repeat(33), null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditEvent(null, null, "ACTION", "USER", null, "SUCCESS", null, "t".repeat(65)));
    }

    private static AuditEvent event(String details) {
        return new AuditEvent(null, null, "AUTH_LOGOUT", "USER", "1", "SUCCESS", details, null);
    }
}
