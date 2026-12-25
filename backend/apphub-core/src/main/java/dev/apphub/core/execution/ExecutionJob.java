package dev.apphub.core.execution;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * A queued unit of work. Every relationship is an explicit column so the database can reject cross-project,
 * cross-target and type-incompatible combinations; payload only carries whitelisted, non-secret input.
 */
@Entity
@Table(name = "execution_jobs")
public class ExecutionJob {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", updatable = false)
    private Long projectId;

    @Column(name = "root_id", nullable = false, updatable = false)
    private Long rootId;

    @Column(name = "target_id", updatable = false)
    private Long targetId;

    @Column(name = "script_id", updatable = false)
    private Long scriptId;

    @Column(name = "script_version_id", updatable = false)
    private Long scriptVersionId;

    @Column(name = "build_script_version_id", updatable = false)
    private Long buildScriptVersionId;

    @Column(name = "start_script_version_id", updatable = false)
    private Long startScriptVersionId;

    @Column(name = "config_version_id", updatable = false)
    private Long configVersionId;

    @Column(name = "cleanup_plan_id", updatable = false)
    private Long cleanupPlanId;

    @Pattern(regexp = "SCAN|COMMAND|SERVICE|STOP|CLEANUP|DEPLOY|ROLLBACK|HEALTH_CHECK")
    @Column(name = "type", nullable = false, length = 16, updatable = false)
    private String type;

    @Pattern(regexp = "QUEUED|RUNNING|SUCCEEDED|FAILED|CANCELLED|TIMED_OUT|UNKNOWN")
    @Column(name = "status", nullable = false, length = 16, columnDefinition = "varchar(16) default 'QUEUED'")
    private String status = "QUEUED";

    @NotBlank
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "json", updatable = false)
    private String payload;

    @Column(name = "requested_by", nullable = false, updatable = false)
    private Long requestedBy;

    @NotBlank
    @Size(max = 32)
    @Column(name = "idempotency_scope", nullable = false, length = 32, updatable = false)
    private String idempotencyScope;

    @NotBlank
    @Size(max = 128)
    @Column(name = "idempotency_key", nullable = false, length = 128, updatable = false)
    private String idempotencyKey;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "request_hash", nullable = false, length = 64, updatable = false)
    private String requestHash;

    @Size(max = 128)
    @Column(name = "lease_owner", length = 128)
    private String leaseOwner;

    @PositiveOrZero
    @Column(name = "lease_generation", nullable = false)
    private long leaseGeneration;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "lease_until", columnDefinition = "datetime(6)")
    private Instant leaseUntil;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "cancel_requested", nullable = false)
    private boolean cancelRequested;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "started_at", columnDefinition = "datetime(6)")
    private Instant startedAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "finished_at", columnDefinition = "datetime(6)")
    private Instant finishedAt;

    @Column(name = "exit_code")
    private Integer exitCode;

    @Size(max = 100)
    @Column(name = "error_code", length = 100)
    private String errorCode;

    @Size(max = 255)
    @Column(name = "log_key", length = 255)
    private String logKey;

    @NotBlank
    @Size(max = 64)
    @Column(name = "trace_id", nullable = false, length = 64, updatable = false)
    private String traceId;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected ExecutionJob() {
    }

    public static ExecutionJob rootScan(Long rootId, Long requestedBy, String payload, String idempotencyKey,
                                        String requestHash, String traceId) {
        ExecutionJob job = new ExecutionJob();
        job.rootId = rootId;
        job.type = "SCAN";
        job.idempotencyScope = "root:" + rootId;
        job.requestedBy = requestedBy;
        job.payload = payload;
        job.idempotencyKey = idempotencyKey;
        job.requestHash = requestHash;
        job.traceId = traceId;
        job.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return job;
    }

    /** A project-scoped task whose script version and configuration are pinned at enqueue time. */
    public static ExecutionJob projectJob(long projectId, long rootId, Long scriptId, Long scriptVersionId,
                                          Long configVersionId, String type, String payload, long requestedBy,
                                          String idempotencyKey, String requestHash, String traceId) {
        ExecutionJob job = new ExecutionJob();
        job.projectId = projectId;
        job.rootId = rootId;
        job.scriptId = scriptId;
        job.scriptVersionId = scriptVersionId;
        job.configVersionId = configVersionId;
        job.type = type;
        job.idempotencyScope = "project:" + projectId;
        job.requestedBy = requestedBy;
        job.payload = payload;
        job.idempotencyKey = idempotencyKey;
        job.requestHash = requestHash;
        job.traceId = traceId;
        job.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return job;
    }

    /** A cleanup task that consumes exactly one frozen plan; the plan reference is a column, not payload. */
    public static ExecutionJob cleanupJob(long projectId, long rootId, long cleanupPlanId, String payload,
                                          long requestedBy, String idempotencyKey, String requestHash,
                                          String traceId) {
        ExecutionJob job = projectJob(projectId, rootId, null, null, null, "CLEANUP", payload, requestedBy,
                idempotencyKey, requestHash, traceId);
        job.cleanupPlanId = cleanupPlanId;
        return job;
    }

    /**
     * A deployment pinned at enqueue time: the target plus its approved build/start script versions and
     * configuration are columns, so the database can reject a job whose references do not belong together.
     */
    public static ExecutionJob deployJob(long projectId, long rootId, long targetId, long buildScriptVersionId,
                                         long startScriptVersionId, long configVersionId, String payload,
                                         long requestedBy, String idempotencyKey, String requestHash, String traceId) {
        ExecutionJob job = projectJob(projectId, rootId, null, null, configVersionId, "DEPLOY", payload,
                requestedBy, idempotencyKey, requestHash, traceId);
        job.targetId = targetId;
        job.buildScriptVersionId = buildScriptVersionId;
        job.startScriptVersionId = startScriptVersionId;
        return job;
    }

    /**
     * A rollback pinned at enqueue time: the same reference columns as a deploy, but they are the exact
     * versions of the release being restored - the job re-uses the historical artifact instead of building.
     */
    public static ExecutionJob rollbackJob(long projectId, long rootId, long targetId, long buildScriptVersionId,
                                           long startScriptVersionId, long configVersionId, String payload,
                                           long requestedBy, String idempotencyKey, String requestHash,
                                           String traceId) {
        ExecutionJob job = projectJob(projectId, rootId, null, null, configVersionId, "ROLLBACK", payload,
                requestedBy, idempotencyKey, requestHash, traceId);
        job.targetId = targetId;
        job.buildScriptVersionId = buildScriptVersionId;
        job.startScriptVersionId = startScriptVersionId;
        return job;
    }

    /**
     * A registered-target health probe: the target is the only reference it needs, and the approved probe
     * configuration travels in the frozen payload, never as a caller-supplied URL.
     */
    public static ExecutionJob healthCheckJob(long projectId, long rootId, long targetId, String payload,
                                              long requestedBy, String idempotencyKey, String requestHash,
                                              String traceId) {
        ExecutionJob job = projectJob(projectId, rootId, null, null, null, "HEALTH_CHECK", payload, requestedBy,
                idempotencyKey, requestHash, traceId);
        job.targetId = targetId;
        return job;
    }

    /**
     * A runtime stop pinned at enqueue time: the target is the only reference column it needs, and the
     * exact instance to stop travels in the frozen payload, never as a caller-supplied PID.
     */
    public static ExecutionJob stopJob(long projectId, long rootId, long targetId, String payload,
                                       long requestedBy, String idempotencyKey, String requestHash,
                                       String traceId) {
        ExecutionJob job = projectJob(projectId, rootId, null, null, null, "STOP", payload, requestedBy,
                idempotencyKey, requestHash, traceId);
        job.targetId = targetId;
        return job;
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getRootId() {
        return rootId;
    }

    public Long getTargetId() {
        return targetId;
    }

    public Long getScriptId() {
        return scriptId;
    }

    public Long getScriptVersionId() {
        return scriptVersionId;
    }

    public Long getBuildScriptVersionId() {
        return buildScriptVersionId;
    }

    public Long getStartScriptVersionId() {
        return startScriptVersionId;
    }

    public Long getConfigVersionId() {
        return configVersionId;
    }

    public Long getCleanupPlanId() {
        return cleanupPlanId;
    }

    public String getType() {
        return type;
    }

    public String getStatus() {
        return status;
    }

    public String getPayload() {
        return payload;
    }

    public Long getRequestedBy() {
        return requestedBy;
    }

    public String getIdempotencyScope() {
        return idempotencyScope;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public String getLeaseOwner() {
        return leaseOwner;
    }

    public long getLeaseGeneration() {
        return leaseGeneration;
    }

    public Instant getLeaseUntil() {
        return leaseUntil;
    }

    public boolean isCancelRequested() {
        return cancelRequested;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public Integer getExitCode() {
        return exitCode;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getLogKey() {
        return logKey;
    }

    public String getTraceId() {
        return traceId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCancelRequested(boolean cancelRequested) {
        this.cancelRequested = cancelRequested;
    }
}
