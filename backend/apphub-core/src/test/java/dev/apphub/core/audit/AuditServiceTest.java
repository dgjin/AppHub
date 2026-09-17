package dev.apphub.core.audit;

import dev.apphub.core.identity.AppUser;
import dev.apphub.core.identity.UserRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuditServiceTest {
    private final AuditRepository audits = mock(AuditRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AuditService service = new AuditService(audits, users);

    @Test
    void persistsAnEventWithAnActorReferenceAndAllRedactedFields() {
        AppUser actor = mock(AppUser.class);
        when(actor.getId()).thenReturn(7L);
        when(users.getReferenceById(7L)).thenReturn(actor);

        service.record(7L, 8L, "USER_UPDATE", "USER", "9", "SUCCESS", "Role changed", "trace-1");

        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audits).save(captor.capture());
        AuditEvent event = captor.getValue();
        assertThat(event.getActorId()).isEqualTo(7L);
        assertThat(event.getProjectId()).isEqualTo(8L);
        assertThat(event.getAction()).isEqualTo("USER_UPDATE");
        assertThat(event.getTargetType()).isEqualTo("USER");
        assertThat(event.getTargetId()).isEqualTo("9");
        assertThat(event.getOutcome()).isEqualTo("SUCCESS");
        assertThat(event.getDetails()).isEqualTo("Role changed");
        assertThat(event.getTraceId()).isEqualTo("trace-1");
    }

    @Test
    void anonymousAuditDoesNotRequireAnInventedUser() {
        service.record(null, null, "AUTH_LOGIN", "USER", null, "FAILURE", null, "trace-2");

        verifyNoInteractions(users);
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audits).save(captor.capture());
        assertThat(captor.getValue().getActorId()).isNull();
    }

    @Test
    void rejectsOversizeDetailsBeforeSaving() {
        assertThatIllegalArgumentException().isThrownBy(() -> service.record(null, null,
                "AUTH_LOGIN", "USER", null, "FAILURE", "d".repeat(4097), "trace-3"));
        verifyNoInteractions(audits);
    }

    @Test
    void doesNotSilentlySwallowPersistenceFailures() {
        DataIntegrityViolationException failure = new DataIntegrityViolationException("Audit insert rejected");
        when(audits.save(any(AuditEvent.class))).thenThrow(failure);

        assertThatThrownBy(() -> service.record(null, null, "AUTH_LOGIN", "USER", null,
                "FAILURE", null, "trace-4")).isSameAs(failure);
    }
}
