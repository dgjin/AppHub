package dev.apphub.core.cleanup;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * A frozen cleanup inventory. The database rejects every UPDATE and DELETE, so re-planning creates a new
 * plan and the stored version acts as the confirmation token for the exact inventory that was reviewed.
 */
@Entity
@Table(name = "cleanup_plans")
public class CleanupPlan {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "version", nullable = false, length = 64, updatable = false)
    private String version;

    @PositiveOrZero
    @Column(name = "project_version", nullable = false, updatable = false)
    private long projectVersion;

    @PositiveOrZero
    @Column(name = "estimated_bytes", updatable = false)
    private Long estimatedBytes;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "expires_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant expiresAt;

    protected CleanupPlan() {
    }

    public CleanupPlan(Long projectId, Long createdBy, String version, long projectVersion, Long estimatedBytes,
                       Instant expiresAt) {
        this.projectId = projectId;
        this.createdBy = createdBy;
        this.version = version;
        this.projectVersion = projectVersion;
        this.estimatedBytes = estimatedBytes;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        this.expiresAt = expiresAt;
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public String getVersion() {
        return version;
    }

    public long getProjectVersion() {
        return projectVersion;
    }

    public Long getEstimatedBytes() {
        return estimatedBytes;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }
}
