package dev.apphub.core.audit;

import com.fasterxml.jackson.annotation.JsonIgnore;
import dev.apphub.core.identity.AppUser;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Entity
@Table(name = "audit_events")
public class AuditEvent {
    public static final int MAX_DETAILS_LENGTH = 4096;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "actor_id", updatable = false, foreignKey = @ForeignKey(name = "fk_audit_events_actor"))
    private AppUser actor;

    @Column(name = "project_id", updatable = false)
    private Long projectId;

    @NotBlank
    @Size(max = 100)
    @Column(name = "action", nullable = false, updatable = false, length = 100)
    private String action;

    @NotBlank
    @Size(max = 100)
    @Column(name = "target_type", nullable = false, updatable = false, length = 100)
    private String targetType;

    @Size(max = 100)
    @Column(name = "target_id", updatable = false, length = 100)
    private String targetId;

    @NotBlank
    @Size(max = 32)
    @Column(name = "outcome", nullable = false, updatable = false, length = 32)
    private String outcome;

    @Size(max = MAX_DETAILS_LENGTH)
    @Column(name = "details", updatable = false, length = MAX_DETAILS_LENGTH)
    private String details;

    @Size(max = 64)
    @Column(name = "trace_id", updatable = false, length = 64)
    private String traceId;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected AuditEvent() {
    }

    /** Details must already be redacted by the caller; never pass secrets or raw request bodies. */
    public AuditEvent(AppUser actor, Long projectId, String action, String targetType,
                      String targetId, String outcome, String details, String traceId) {
        this.actor = actor;
        this.projectId = projectId;
        this.action = requireText(action, "action", 100);
        this.targetType = requireText(targetType, "targetType", 100);
        this.targetId = optionalText(targetId, "targetId", 100);
        this.outcome = requireText(outcome, "outcome", 32);
        this.details = optionalText(details, "details", MAX_DETAILS_LENGTH);
        this.traceId = optionalText(traceId, "traceId", 64);
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public Long getActorId() {
        return actor == null ? null : actor.getId();
    }

    public Long getProjectId() {
        return projectId;
    }

    public String getAction() {
        return action;
    }

    public String getTargetType() {
        return targetType;
    }

    public String getTargetId() {
        return targetId;
    }

    public String getOutcome() {
        return outcome;
    }

    public String getDetails() {
        return details;
    }

    public String getTraceId() {
        return traceId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    private static String requireText(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must be nonblank");
        }
        return optionalText(value, field, maxLength);
    }

    private static String optionalText(String value, String field, int maxLength) {
        if (value != null && value.length() > maxLength) {
            throw new IllegalArgumentException(field + " must be at most " + maxLength + " characters");
        }
        return value;
    }
}
