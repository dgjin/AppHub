package dev.apphub.core.execution;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * Observed long-running process. Desired state, observed status and health are separate columns so an
 * unreachable process is recorded as unknown instead of being reported as stopped.
 */
@Entity
@Table(name = "service_instances")
public class ServiceInstance {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "target_id")
    private Long targetId;

    @Column(name = "job_id", nullable = false, updatable = false)
    private Long jobId;

    @Column(name = "runner_id", nullable = false)
    private Long runnerId;

    @NotBlank
    @Size(max = 128)
    @Column(name = "execution_token", nullable = false, unique = true, length = 128)
    private String executionToken;

    @Positive
    @Column(name = "pid")
    private Long pid;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "process_started_at", columnDefinition = "datetime(6)")
    private Instant processStartedAt;

    @Size(max = 128)
    @Column(name = "host_boot_id", length = 128)
    private String hostBootId;

    @Positive
    @Column(name = "process_group_id")
    private Long processGroupId;

    @NotBlank
    @Size(max = 128)
    @Column(name = "run_as", nullable = false, length = 128)
    private String runAs;

    @Pattern(regexp = "RUNNING|STOPPED")
    @Column(name = "desired_state", nullable = false, length = 16, columnDefinition = "varchar(16) default 'RUNNING'")
    private String desiredState = "RUNNING";

    @Pattern(regexp = "STARTING|RUNNING|STOPPING|STOPPED|FAILED|UNKNOWN")
    @Column(name = "status", nullable = false, length = 16, columnDefinition = "varchar(16) default 'STARTING'")
    private String status = "STARTING";

    @Min(1)
    @Max(65535)
    @Column(name = "port")
    private Integer port;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "observed_at", columnDefinition = "datetime(6)")
    private Instant observedAt;

    @Pattern(regexp = "UP|DOWN|UNKNOWN")
    @Column(name = "health_status", nullable = false, length = 16,
            columnDefinition = "varchar(16) default 'UNKNOWN'")
    private String healthStatus = "UNKNOWN";

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "health_checked_at", columnDefinition = "datetime(6)")
    private Instant healthCheckedAt;

    @PositiveOrZero
    @Column(name = "health_latency_ms")
    private Long healthLatencyMs;

    @Size(max = 100)
    @Column(name = "health_error_code", length = 100)
    private String healthErrorCode;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected ServiceInstance() {
    }

    public ServiceInstance(Long projectId, Long jobId, Long runnerId, String executionToken, String runAs) {
        this.projectId = projectId;
        this.jobId = jobId;
        this.runnerId = runnerId;
        this.executionToken = executionToken;
        this.runAs = runAs;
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

    public Long getRunnerId() {
        return runnerId;
    }

    public String getExecutionToken() {
        return executionToken;
    }

    public Long getPid() {
        return pid;
    }

    public Instant getProcessStartedAt() {
        return processStartedAt;
    }

    public String getHostBootId() {
        return hostBootId;
    }

    public Long getProcessGroupId() {
        return processGroupId;
    }

    public String getRunAs() {
        return runAs;
    }

    public String getDesiredState() {
        return desiredState;
    }

    public String getStatus() {
        return status;
    }

    public Integer getPort() {
        return port;
    }

    public Instant getObservedAt() {
        return observedAt;
    }

    public String getHealthStatus() {
        return healthStatus;
    }

    public Instant getHealthCheckedAt() {
        return healthCheckedAt;
    }

    public Long getHealthLatencyMs() {
        return healthLatencyMs;
    }

    public String getHealthErrorCode() {
        return healthErrorCode;
    }

    public Long getVersion() {
        return version;
    }

    public void setTargetId(Long targetId) {
        this.targetId = targetId;
    }

    public void setDesiredState(String desiredState) {
        this.desiredState = desiredState;
    }

    public void recordObservation(String status, Instant observedAt) {
        this.status = status;
        this.observedAt = observedAt;
    }

    public void recordHealth(String healthStatus, Instant checkedAt, Long latencyMs, String errorCode) {
        this.healthStatus = healthStatus;
        this.healthCheckedAt = checkedAt;
        this.healthLatencyMs = latencyMs;
        this.healthErrorCode = errorCode;
    }
}
