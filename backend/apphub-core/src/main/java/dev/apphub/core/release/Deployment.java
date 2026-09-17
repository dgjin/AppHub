package dev.apphub.core.release;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * One deploy or rollback attempt. Rollback appends a new row that references the previous release rather
 * than rewriting history, so the deployment log stays append-only.
 */
@Entity
@Table(name = "deployments")
public class Deployment {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "target_id", nullable = false, updatable = false)
    private Long targetId;

    @Column(name = "job_id", nullable = false, unique = true)
    private Long jobId;

    @Column(name = "service_instance_id")
    private Long serviceInstanceId;

    @Column(name = "release_id")
    private Long releaseId;

    @Column(name = "config_version_id", nullable = false, updatable = false)
    private Long configVersionId;

    @Column(name = "previous_release_id")
    private Long previousReleaseId;

    @Pattern(regexp = "DEPLOY|ROLLBACK")
    @Column(name = "operation", nullable = false, length = 16, updatable = false)
    private String operation;

    @Pattern(regexp = "QUEUED|BUILDING|STARTING|VERIFYING|SUCCEEDED|FAILED|CANCELLED|TIMED_OUT|UNKNOWN")
    @Column(name = "status", nullable = false, length = 16, columnDefinition = "varchar(16) default 'QUEUED'")
    private String status = "QUEUED";

    @Column(name = "requested_by", nullable = false, updatable = false)
    private Long requestedBy;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "started_at", columnDefinition = "datetime(6)")
    private Instant startedAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "finished_at", columnDefinition = "datetime(6)")
    private Instant finishedAt;

    @Size(max = 100)
    @Column(name = "error_code", length = 100)
    private String errorCode;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected Deployment() {
    }

    public Deployment(Long projectId, Long targetId, Long jobId, Long configVersionId, String operation,
                      Long requestedBy) {
        this.projectId = projectId;
        this.targetId = targetId;
        this.jobId = jobId;
        this.configVersionId = configVersionId;
        this.operation = operation;
        this.requestedBy = requestedBy;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getTargetId() {
        return targetId;
    }

    public Long getJobId() {
        return jobId;
    }

    public Long getServiceInstanceId() {
        return serviceInstanceId;
    }

    public Long getReleaseId() {
        return releaseId;
    }

    public Long getConfigVersionId() {
        return configVersionId;
    }

    public Long getPreviousReleaseId() {
        return previousReleaseId;
    }

    public String getOperation() {
        return operation;
    }

    public String getStatus() {
        return status;
    }

    public Long getRequestedBy() {
        return requestedBy;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setServiceInstanceId(Long serviceInstanceId) {
        this.serviceInstanceId = serviceInstanceId;
    }

    public void setReleaseId(Long releaseId) {
        this.releaseId = releaseId;
    }

    public void setPreviousReleaseId(Long previousReleaseId) {
        this.previousReleaseId = previousReleaseId;
    }
}
