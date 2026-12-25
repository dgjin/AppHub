package dev.apphub.runner.execution;

import dev.apphub.core.authorization.Capability;
import dev.apphub.core.authorization.ProjectAccess;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectRole;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.HealthProbe;
import dev.apphub.core.execution.JobLeaseService;
import dev.apphub.core.execution.JobLogStore;
import dev.apphub.core.execution.JobRecoveryService;
import dev.apphub.core.execution.ManagedProcessStopper;
import dev.apphub.core.execution.ManagedProcessVerifier;
import dev.apphub.core.project.ProjectDirectoryScanner;
import dev.apphub.core.project.RootPathPolicy;
import dev.apphub.core.release.ArtifactStore;
import dev.apphub.core.release.TargetLeaseService;
import dev.apphub.runner.RunnerProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * One pass of the runner: claim queued work with a short transaction, execute each job from its frozen
 * payload, stream its output to disk, and write the outcome back under the lease generation it was claimed
 * with. Command jobs run one approved script once; deployment jobs build first, publish only a verified
 * immutable release, and only then switch the target over with a short stop: the old instance is stopped
 * only after the new and the recovery start plans are ready, its exit is confirmed, the new instance is
 * probed for real, and the active pointer moves only behind that confirmation. A rollback job re-verifies
 * the retained artifact of the exact release it names and runs the same switch without ever building a
 * new artifact. Health check jobs verify
 * the recorded process identity before probing the registered loopback path, so an instance is only ever
 * reported up from a real measurement. A stop job verifies the named instance's recorded process identity
 * before signalling anything and records STOPPED only after every captured process was observed gone,
 * re-reading the requester's STOP authorization first, exactly as a deployment re-checks its own. A scan
 * job re-checks the requester's ADMIN standing and its registered root, walks the directory tree without
 * executing anything, and registers or refreshes every application it actually found; discovered scripts
 * stay candidates in the job log. A deployment or rollback runs only while the requester's current
 * authorization for that target still stands - re-read when the job is claimed and again before a running
 * instance is stopped - so an approval withdrawn after enqueue refuses the job instead of acting on it. A
 * job type this runner cannot execute is frozen as UNKNOWN rather
 * than left running or silently dropped, and a process that could not be confirmed stopped never becomes
 * TIMED_OUT.
 */
public final class RunnerJobLoop {
    private final JdbcTemplate jdbc;
    private final JobLeaseService leases;
    private final JobRecoveryService recovery;
    private final JobLogStore logs;
    private final ProcessLauncher processes;
    private final ObjectMapper json;
    private final RunnerProperties properties;
    private final ArtifactStore artifacts;
    private final TargetLeaseService targetLeases;
    private final HealthProbe probes;
    private final ServiceSwitchover switchover;
    private final ProjectDirectoryScanner scanner;

    public RunnerJobLoop(JdbcTemplate jdbc, JobLeaseService leases, JobRecoveryService recovery, JobLogStore logs,
                         ProcessLauncher processes, ObjectMapper json, RunnerProperties properties,
                         ArtifactStore artifacts, TargetLeaseService targetLeases, HealthProbe probes,
                         ServiceSwitchover switchover) {
        this.jdbc = jdbc;
        this.leases = leases;
        this.recovery = recovery;
        this.logs = logs;
        this.processes = processes;
        this.json = json;
        this.properties = properties;
        this.artifacts = artifacts;
        this.targetLeases = targetLeases;
        this.probes = probes;
        this.switchover = switchover;
        this.scanner = new ProjectDirectoryScanner(json);
    }

    /**
     * Startup reconciliation: freeze work whose holder disappeared before claiming anything new, and recycle
     * target leases whose job already recorded a confirmed terminal outcome (the crash window between that
     * write-back and the release would otherwise freeze the target forever). A lease held by an unconfirmed
     * outcome is never recycled.
     */
    public List<Long> reconcile() {
        targetLeases.releaseTerminalLeases();
        return recovery.freezeExpiredLeases(properties.maxJobsPerPass() * 10);
    }

    public PassReport runOnce() {
        String identity = requireIdentity();
        List<JobLeaseService.Claimed> claimed = leases.claim(identity, properties.maxJobsPerPass());
        List<Long> succeeded = new ArrayList<>();
        List<Long> failed = new ArrayList<>();
        List<Long> frozen = new ArrayList<>();
        List<Long> unsupported = new ArrayList<>();
        for (JobLeaseService.Claimed lease : claimed) {
            switch (execute(identity, lease)) {
                case SUCCEEDED -> succeeded.add(lease.jobId());
                case FAILED -> failed.add(lease.jobId());
                case FROZEN -> frozen.add(lease.jobId());
                case UNSUPPORTED -> unsupported.add(lease.jobId());
            }
        }
        return new PassReport(claimed.size(), succeeded, failed, frozen, unsupported);
    }

    private Verdict execute(String identity, JobLeaseService.Claimed lease) {
        Map<String, Object> job = jdbc.queryForMap("""
                SELECT project_id, target_id, root_id, script_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, payload, requested_by
                FROM execution_jobs WHERE id = ?
                """, lease.jobId());
        String type = (String) job.get("type");
        logs.append(lease.jobId(), "# " + type + " job " + lease.jobId() + " claimed by " + identity
                + " (lease generation " + lease.generation() + ")\n");
        return switch (type) {
            case "COMMAND" -> executeCommand(identity, lease, job);
            case "DEPLOY" -> executeDeploy(identity, lease, job);
            case "ROLLBACK" -> executeRollback(identity, lease, job);
            case "HEALTH_CHECK" -> executeHealthCheck(identity, lease, job);
            case "STOP" -> executeStop(identity, lease, job);
            case "SCAN" -> executeScan(identity, lease, job);
            default -> {
                // Claimed but not executable by this runner stage: release it as unknown instead of holding it.
                leases.freeze(lease.jobId(), identity, lease.generation(), "RUNNER_TYPE_UNSUPPORTED");
                logs.append(lease.jobId(), "# not executed: this runner stage runs commands, builds, rolls"
                        + " back, stops, checks services and scans roots\n");
                yield Verdict.UNSUPPORTED;
            }
        };
    }

    /** One approved command script, spawned once from its frozen payload. */
    private Verdict executeCommand(String identity, JobLeaseService.Claimed lease, Map<String, Object> job) {
        Long projectId = job.get("project_id") == null ? null : ((Number) job.get("project_id")).longValue();
        // An approval can be withdrawn between enqueue and claim, so the state is rechecked before spawning.
        if (!scriptStillRunnable(job.get("script_id"))) {
            logs.append(lease.jobId(), "# refused: the script is disabled or archived\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, "SCRIPT_UNAVAILABLE");
            return Verdict.FAILED;
        }
        Path projectDirectory;
        try {
            projectDirectory = projectDirectoryOf(projectId);
        } catch (RuntimeException missing) {
            leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, "PROJECT_DIRECTORY_MISSING");
            return Verdict.FAILED;
        }
        JobExecutionPlan.Result planned = JobExecutionPlan.of(readPayload(job.get("payload")), projectDirectory,
                baselineEnvironment());
        if (!planned.usable()) {
            // Nothing was spawned, so no side effect exists to be uncertain about.
            logs.append(lease.jobId(), "# refused before spawn: " + planned.failureCode() + "\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, planned.failureCode());
            return Verdict.FAILED;
        }
        JobExecutionPlan plan = planned.plan();
        logs.append(lease.jobId(), "# exec " + String.join(" ", plan.command()) + "\n");
        return settleProcess(identity, lease, spawn(lease, plan)).verdict();
    }

    /** One deployment build: the process runs from its frozen payload, and only a verified artifact publishes. */
    private Verdict executeDeploy(String identity, JobLeaseService.Claimed lease, Map<String, Object> job) {
        long projectId = ((Number) job.get("project_id")).longValue();
        long targetId = ((Number) job.get("target_id")).longValue();
        long requesterId = ((Number) job.get("requested_by")).longValue();
        long buildVersionId = ((Number) job.get("build_script_version_id")).longValue();
        Long startVersionId = ((Number) job.get("start_script_version_id")).longValue();
        long configVersionId = ((Number) job.get("config_version_id")).longValue();
        // The permission can be withdrawn between enqueue and claim, so the requester's current
        // authorization for this target is re-read before anything is built or spawned.
        if (!requesterStillAuthorized(projectId, targetId, requesterId)) {
            logs.append(lease.jobId(), "# refused before spawn: AUTHORIZATION_REVOKED\n");
            return refuseDeploy(identity, lease, "AUTHORIZATION_REVOKED");
        }
        // The approval can be withdrawn between enqueue and claim, so the build script is rechecked first.
        String sourceRevision = buildSourceRevision(projectId, buildVersionId);
        if (sourceRevision == null) {
            logs.append(lease.jobId(), "# refused: the build script is disabled or archived\n");
            return refuseDeploy(identity, lease, "SCRIPT_UNAVAILABLE");
        }
        Path projectDirectory;
        try {
            projectDirectory = projectDirectoryOf(projectId);
        } catch (RuntimeException missing) {
            return refuseDeploy(identity, lease, "PROJECT_DIRECTORY_MISSING");
        }
        JobExecutionPlan.Result planned = JobExecutionPlan.of(readPayload(job.get("payload")), projectDirectory,
                baselineEnvironment());
        if (!planned.usable()) {
            logs.append(lease.jobId(), "# refused before spawn: " + planned.failureCode() + "\n");
            return refuseDeploy(identity, lease, planned.failureCode());
        }
        DeployFields fields = readDeployFields(job.get("payload"));
        if (fields.version() == null || fields.version().isBlank() || fields.artifactPath() == null
                || fields.artifactPath().isBlank()) {
            logs.append(lease.jobId(), "# refused before spawn: DEPLOY_PAYLOAD_INCOMPLETE\n");
            return refuseDeploy(identity, lease, "DEPLOY_PAYLOAD_INCOMPLETE");
        }
        // The target execution lease serializes deploys of one target and is taken before any execution state
        // changes: a second deploy - or one arriving while an unconfirmed stop still holds the lease - is
        // refused here, before a process exists. The lease is released only after a confirmed terminal
        // write-back; an unconfirmed (frozen) outcome keeps it so nobody takes the target over concurrently.
        if (!targetLeases.acquire(projectId, targetId, lease.jobId())) {
            logs.append(lease.jobId(), "# refused before spawn: TARGET_BUSY\n");
            return refuseDeploy(identity, lease, "TARGET_BUSY");
        }
        boolean targetFrozen = false;
        try {
            // A deploy job always has its deployment record; a missing one is refused before anything is spawned.
            int building = jdbc.update("""
                    UPDATE deployments SET status = 'BUILDING', started_at = COALESCE(started_at, CURRENT_TIMESTAMP(6))
                    WHERE job_id = ? AND status = 'QUEUED'
                    """, lease.jobId());
            if (building == 0) {
                return refuseDeploy(identity, lease, "DEPLOYMENT_ROW_MISSING");
            }
            JobExecutionPlan plan = planned.plan();
            logs.append(lease.jobId(), "# build " + String.join(" ", plan.command()) + "\n");
            ProcessRunner.Outcome outcome = spawn(lease, plan);
            if (!outcome.succeeded()) {
                Settlement settlement = settleProcess(identity, lease, outcome);
                if (settlement.written()) {
                    syncDeployment(lease.jobId(), settlement.status(), settlement.errorCode());
                }
                targetFrozen = settlement.verdict() == Verdict.FROZEN;
                return settlement.verdict();
            }
            // The build exited cleanly; publish only a real, complete artifact, then switch the target over.
            long releaseId;
            try {
                releaseId = publishRelease(lease.jobId(), projectId, targetId, buildVersionId, startVersionId,
                        configVersionId, fields, projectDirectory, sourceRevision);
            } catch (DomainException refusal) {
                logs.append(lease.jobId(), "# refused to publish: " + refusal.getCode() + "\n");
                boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "FAILED",
                        outcome.exitCode(), refusal.getCode());
                targetFrozen = !written;
                if (written) {
                    syncDeployment(lease.jobId(), "FAILED", refusal.getCode());
                }
                return written ? Verdict.FAILED : Verdict.FROZEN;
            }
            // A build can run for a long time: the requester's authorization is re-read once more before the
            // running instance is actually stopped, so a revocation during the build refuses the switch with
            // the old instance untouched.
            if (!requesterStillAuthorized(projectId, targetId, requesterId)) {
                logs.append(lease.jobId(), "# refused before stopping the running instance: AUTHORIZATION_REVOKED\n");
                return refuseDeploy(identity, lease, "AUTHORIZATION_REVOKED");
            }
            // The switchover writes the deployment's intermediate and terminal rows itself; this loop only
            // settles the job under its lease and keeps the target lease whenever the outcome is unconfirmed.
            return switch (switchover.run(lease.jobId(), projectId, targetId, releaseId, identity,
                    baselineEnvironment())) {
                case ServiceSwitchover.Switched ignored -> {
                    boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "SUCCEEDED",
                            outcome.exitCode(), null);
                    targetFrozen = !written;
                    yield written ? Verdict.SUCCEEDED : Verdict.FROZEN;
                }
                case ServiceSwitchover.Recovered recovered -> {
                    boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "FAILED",
                            outcome.exitCode(), recovered.failureCode());
                    targetFrozen = !written;
                    yield written ? Verdict.FAILED : Verdict.FROZEN;
                }
                case ServiceSwitchover.FailedNoRecovery failed -> {
                    boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "FAILED",
                            outcome.exitCode(), failed.failureCode());
                    targetFrozen = !written;
                    yield written ? Verdict.FAILED : Verdict.FROZEN;
                }
                case ServiceSwitchover.RefusedBeforeStop refused -> {
                    yield refuseDeploy(identity, lease, refused.failureCode());
                }
                case ServiceSwitchover.Frozen frozen -> {
                    leases.freeze(lease.jobId(), identity, lease.generation(), frozen.failureCode());
                    logs.append(lease.jobId(), "# frozen: " + frozen.failureCode() + "\n");
                    // An unconfirmed switchover keeps the target lease: nobody may take the target over.
                    targetFrozen = true;
                    yield Verdict.FROZEN;
                }
            };
        } finally {
            if (!targetFrozen) {
                targetLeases.release(projectId, targetId, lease.jobId());
            }
        }
    }

    /**
     * One rollback: the exact release named by the job is re-read and its retained artifact is re-verified
     * against the recorded digest before anything is stopped, and then the same short-stop switchover
     * restores it. The build script is never executed and the release's pinned configuration/secret/start
     * versions stay exactly as published. A release that is gone, unverified (legacy-unverified) or no
     * longer retained with matching bytes is refused while the running instance is still untouched.
     */
    private Verdict executeRollback(String identity, JobLeaseService.Claimed lease, Map<String, Object> job) {
        long projectId = ((Number) job.get("project_id")).longValue();
        long targetId = ((Number) job.get("target_id")).longValue();
        long requesterId = ((Number) job.get("requested_by")).longValue();
        // The permission can be withdrawn between enqueue and claim, so it is re-read before the payload is
        // even interpreted and before any retained artifact or running instance is touched.
        if (!requesterStillAuthorized(projectId, targetId, requesterId)) {
            logs.append(lease.jobId(), "# refused before stopping anything: AUTHORIZATION_REVOKED\n");
            return refuseDeploy(identity, lease, "AUTHORIZATION_REVOKED");
        }
        Long releaseId = readRollbackReleaseId(job.get("payload"));
        if (releaseId == null) {
            logs.append(lease.jobId(), "# refused before stopping anything: ROLLBACK_PAYLOAD_INCOMPLETE\n");
            return refuseDeploy(identity, lease, "ROLLBACK_PAYLOAD_INCOMPLETE");
        }
        // The release row is the authority for what will be restored; the payload only names its id.
        List<ReleaseRecord> found = jdbc.query("""
                SELECT version_label, artifact_digest, storage_key, verified FROM releases
                WHERE project_id = ? AND target_id = ? AND id = ?
                """, (rs, rowNum) -> new ReleaseRecord(rs.getString("version_label"),
                rs.getString("artifact_digest"), rs.getString("storage_key"), rs.getBoolean("verified")),
                projectId, targetId, releaseId);
        if (found.isEmpty()) {
            logs.append(lease.jobId(), "# refused before stopping anything: RELEASE_UNAVAILABLE\n");
            return refuseDeploy(identity, lease, "RELEASE_UNAVAILABLE");
        }
        ReleaseRecord release = found.get(0);
        if (!release.verified()) {
            logs.append(lease.jobId(), "# refused before stopping anything: RELEASE_UNVERIFIED\n");
            return refuseDeploy(identity, lease, "RELEASE_UNVERIFIED");
        }
        try {
            artifacts.verifyRetained(release.storageKey(), release.artifactDigest());
        } catch (DomainException refusal) {
            logs.append(lease.jobId(), "# refused before stopping anything: " + refusal.getCode() + "\n");
            return refuseDeploy(identity, lease, refusal.getCode());
        }
        logs.append(lease.jobId(), "# rollback re-uses retained release " + release.label() + "; no build\n");
        // The same target lease as a deploy: a rollback is serialized with any other execution on the target.
        if (!targetLeases.acquire(projectId, targetId, lease.jobId())) {
            logs.append(lease.jobId(), "# refused before spawn: TARGET_BUSY\n");
            return refuseDeploy(identity, lease, "TARGET_BUSY");
        }
        boolean targetFrozen = false;
        try {
            // The rollback has no build window, but the stop is still the destructive step: the authorization
            // is re-read immediately before it, so a revocation refuses the rollback with the instance intact.
            if (!requesterStillAuthorized(projectId, targetId, requesterId)) {
                logs.append(lease.jobId(), "# refused before stopping the running instance: AUTHORIZATION_REVOKED\n");
                return refuseDeploy(identity, lease, "AUTHORIZATION_REVOKED");
            }
            return switch (switchover.runRollback(lease.jobId(), projectId, targetId, releaseId, identity,
                    baselineEnvironment())) {
                case ServiceSwitchover.Switched ignored -> {
                    boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "SUCCEEDED",
                            null, null);
                    targetFrozen = !written;
                    yield written ? Verdict.SUCCEEDED : Verdict.FROZEN;
                }
                case ServiceSwitchover.Recovered recovered -> {
                    boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null,
                            recovered.failureCode());
                    targetFrozen = !written;
                    yield written ? Verdict.FAILED : Verdict.FROZEN;
                }
                case ServiceSwitchover.FailedNoRecovery failed -> {
                    boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null,
                            failed.failureCode());
                    targetFrozen = !written;
                    yield written ? Verdict.FAILED : Verdict.FROZEN;
                }
                case ServiceSwitchover.RefusedBeforeStop refused ->
                        refuseDeploy(identity, lease, refused.failureCode());
                case ServiceSwitchover.Frozen frozen -> {
                    leases.freeze(lease.jobId(), identity, lease.generation(), frozen.failureCode());
                    logs.append(lease.jobId(), "# frozen: " + frozen.failureCode() + "\n");
                    // An unconfirmed switchover keeps the target lease: nobody may take the target over.
                    targetFrozen = true;
                    yield Verdict.FROZEN;
                }
            };
        } finally {
            if (!targetFrozen) {
                targetLeases.release(projectId, targetId, lease.jobId());
            }
        }
    }

    /**
     * One health check: the process identity recorded for the target's newest open instance is verified
     * first, and only a process that survives that check is probed. An instance whose recorded process is
     * gone is recorded DOWN/FAILED whatever answers on its port, and a probe failure is stored as the
     * measurement it is - health is never inferred from the fact that something was once spawned.
     */
    private Verdict executeHealthCheck(String identity, JobLeaseService.Claimed lease, Map<String, Object> job) {
        long projectId = ((Number) job.get("project_id")).longValue();
        long targetId = ((Number) job.get("target_id")).longValue();
        HealthFields fields = readHealthFields(job.get("payload"));
        if (!fields.valid()) {
            logs.append(lease.jobId(), "# refused before probing: HEALTH_CHECK_PAYLOAD_INVALID\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null,
                    "HEALTH_CHECK_PAYLOAD_INVALID");
            return Verdict.FAILED;
        }
        InstanceIdentity instance = latestOpenInstance(projectId, targetId);
        if (instance == null) {
            // Nothing open to observe: the check fails without touching any instance row.
            logs.append(lease.jobId(), "# refused before probing: HEALTH_NO_INSTANCE\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, "HEALTH_NO_INSTANCE");
            return Verdict.FAILED;
        }
        ManagedProcessVerifier.State state = ManagedProcessVerifier.verify(instance.pid(), instance.processStartedAt(),
                instance.hostBootId());
        if (state != ManagedProcessVerifier.State.ALIVE) {
            String errorCode = state == ManagedProcessVerifier.State.EXITED
                    ? "PROCESS_EXITED" : "PROCESS_IDENTITY_MISMATCH";
            // The recorded process is gone, so nothing that answers on the port may read as this instance healthy.
            InstanceObservations.recordProcessLoss(jdbc, instance.id(), errorCode);
            logs.append(lease.jobId(), "# instance " + instance.id() + " does not match the recorded process: "
                    + errorCode + "\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "SUCCEEDED", null, null);
            return Verdict.SUCCEEDED;
        }
        HealthProbe.ProbeResult result = probes.probe(fields.port(), fields.healthPath(),
                Duration.ofSeconds(fields.timeoutSeconds()));
        InstanceObservations.recordProbe(jdbc, instance.id(), result);
        logs.append(lease.jobId(), "# instance " + instance.id() + " probed " + result.status()
                + (result.errorCode() == null ? "" : " (" + result.errorCode() + ")")
                + " in " + result.latencyMs() + "ms\n");
        // The measurement itself is the job: a DOWN answer is a successful check of an unhealthy service.
        leases.finish(lease.jobId(), identity, lease.generation(), "SUCCEEDED", null, null);
        return Verdict.SUCCEEDED;
    }

    /**
     * One runtime stop: the exact instance named by the frozen payload has its recorded process identity
     * verified before any signal, and only a tree observed gone is recorded STOPPED. A record without
     * usable identity is never signalled - it freezes the target as UNKNOWN instead of being reported
     * stopped. The target execution lease serializes the stop with any deploy or rollback of the same
     * target, so a concurrent execution - or one whose unconfirmed outcome froze the target - is refused
     * before anything is touched.
     */
    private Verdict executeStop(String identity, JobLeaseService.Claimed lease, Map<String, Object> job) {
        long projectId = ((Number) job.get("project_id")).longValue();
        long targetId = ((Number) job.get("target_id")).longValue();
        long requesterId = ((Number) job.get("requested_by")).longValue();
        // The permission can be withdrawn between enqueue and claim, and stopping is destructive: the
        // requester's current STOP authorization is re-read before any instance row or process is touched.
        if (!requesterStillAuthorizedToStop(projectId, requesterId)) {
            logs.append(lease.jobId(), "# refused before stopping anything: AUTHORIZATION_REVOKED\n");
            return refuseStop(identity, lease, "AUTHORIZATION_REVOKED");
        }
        Long instanceId = readStopInstanceId(job.get("payload"));
        if (instanceId == null) {
            logs.append(lease.jobId(), "# refused before stopping anything: STOP_PAYLOAD_INCOMPLETE\n");
            return refuseStop(identity, lease, "STOP_PAYLOAD_INCOMPLETE");
        }
        // The instance row is the authority for what will be stopped; the payload only names its id, and
        // the row must belong to this job's project and target or it is not the instance this job froze.
        List<StopInstanceRecord> found = jdbc.query("""
                SELECT id, status, pid, process_started_at, host_boot_id FROM service_instances
                WHERE id = ? AND project_id = ? AND target_id = ?
                """, (rs, rowNum) -> {
            long pid = rs.getLong("pid");
            Long recordedPid = rs.wasNull() ? null : pid;
            Timestamp startedAt = rs.getTimestamp("process_started_at");
            return new StopInstanceRecord(rs.getLong("id"), rs.getString("status"), recordedPid,
                    startedAt == null ? null : startedAt.toInstant(), rs.getString("host_boot_id"));
        }, instanceId, projectId, targetId);
        if (found.isEmpty()) {
            logs.append(lease.jobId(), "# refused before stopping anything: INSTANCE_NOT_FOUND\n");
            return refuseStop(identity, lease, "INSTANCE_NOT_FOUND");
        }
        StopInstanceRecord instance = found.get(0);
        // An instance already recorded stopped needs no signal: the requested state already holds.
        if ("STOPPED".equals(instance.status())) {
            logs.append(lease.jobId(), "# instance " + instance.id() + " is already recorded stopped\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "SUCCEEDED", null, null);
            return Verdict.SUCCEEDED;
        }
        if (!targetLeases.acquire(projectId, targetId, lease.jobId())) {
            logs.append(lease.jobId(), "# refused before stopping anything: TARGET_BUSY\n");
            return refuseStop(identity, lease, "TARGET_BUSY");
        }
        boolean targetFrozen = false;
        try {
            jdbc.update("""
                    UPDATE service_instances SET desired_state = 'STOPPED', status = 'STOPPING', observed_at = ?
                    WHERE id = ? AND status <> 'STOPPED'
                    """, Timestamp.from(Instant.now()), instance.id());
            ManagedProcessStopper.Result stop = ManagedProcessStopper.stop(instance.pid(),
                    instance.processStartedAt(), instance.hostBootId());
            if (!stop.confirmed()) {
                // Unconfirmed: the instance is never reported stopped and the target stays frozen as
                // UNKNOWN under this lease, exactly like an unconfirmed switchover.
                jdbc.update("""
                        UPDATE service_instances SET desired_state = 'STOPPED', status = 'UNKNOWN', observed_at = ?
                        WHERE id = ?
                        """, Timestamp.from(Instant.now()), instance.id());
                logs.append(lease.jobId(), "# instance " + instance.id() + " not confirmed stopped ("
                        + stop.errorCode() + "); target frozen\n");
                leases.freeze(lease.jobId(), identity, lease.generation(), stop.errorCode());
                targetFrozen = true;
                return Verdict.FROZEN;
            }
            jdbc.update("""
                    UPDATE service_instances SET desired_state = 'STOPPED', status = 'STOPPED', observed_at = ?
                    WHERE id = ?
                    """, Timestamp.from(Instant.now()), instance.id());
            logs.append(lease.jobId(), "# instance " + instance.id() + " stopped (" + stop.outcome() + ")\n");
            boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "SUCCEEDED", null, null);
            targetFrozen = !written;
            return written ? Verdict.SUCCEEDED : Verdict.FROZEN;
        } finally {
            if (!targetFrozen) {
                targetLeases.release(projectId, targetId, lease.jobId());
            }
        }
    }

    /**
     * One scan: the requester's ADMIN standing and the registered root are re-read exactly as the API
     * checked them, and then the registered directory tree is walked for real without executing anything.
     * Every application found refreshes its project row in place or registers a new one, keyed by the
     * (root_id, path_hash) identity; an archived project is never resurrected, and a path a concurrent scan
     * registered first becomes an ordinary refresh instead of a failed job. Discovered scripts are written
     * to the job log as candidates only, never executed.
     */
    private Verdict executeScan(String identity, JobLeaseService.Claimed lease, Map<String, Object> job) {
        long rootId = ((Number) job.get("root_id")).longValue();
        long requesterId = ((Number) job.get("requested_by")).longValue();
        // A scan writes the registry, so the same claim-time re-read as every other job applies: an
        // approval withdrawn between enqueue and claim refuses the scan before anything is touched.
        if (!requesterStillAdmin(requesterId)) {
            logs.append(lease.jobId(), "# refused: AUTHORIZATION_REVOKED\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, "AUTHORIZATION_REVOKED");
            return Verdict.FAILED;
        }
        List<RootRecord> roots = jdbc.query("""
                SELECT canonical_path, enabled FROM project_roots WHERE id = ?
                """, (rs, rowNum) -> new RootRecord(rs.getString("canonical_path"), rs.getBoolean("enabled")),
                rootId);
        // The root can be disabled or removed between enqueue and claim, so the scan refuses rather than
        // walking a path nobody registered any more.
        if (roots.isEmpty() || !roots.get(0).enabled()) {
            logs.append(lease.jobId(), "# refused: SCAN_ROOT_UNAVAILABLE\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, "SCAN_ROOT_UNAVAILABLE");
            return Verdict.FAILED;
        }
        ProjectDirectoryScanner.ScanResult scanned;
        try {
            scanned = scanner.scan(Path.of(roots.get(0).canonicalPath()));
        } catch (IOException | RuntimeException unavailable) {
            // A root that no longer resolves to a readable directory is a refusal, never a half-registered
            // scan result.
            logs.append(lease.jobId(), "# refused: SCAN_ROOT_UNAVAILABLE (" + unavailable + ")\n");
            leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, "SCAN_ROOT_UNAVAILABLE");
            return Verdict.FAILED;
        }
        int registered = 0;
        int refreshed = 0;
        int archivedSkipped = 0;
        for (ProjectDirectoryScanner.DiscoveredProject project : scanned.projects()) {
            switch (storeProject(lease.jobId(), rootId, project)) {
                case REGISTERED -> registered++;
                case REFRESHED -> refreshed++;
                case ARCHIVED -> archivedSkipped++;
            }
        }
        logs.append(lease.jobId(), "# scan complete: " + registered + " registered, " + refreshed + " refreshed, "
                + archivedSkipped + " archived skipped; " + scanned.directoriesVisited() + " directories examined"
                + (scanned.truncated() ? " (truncated at the directory budget)" : "") + "\n");
        leases.finish(lease.jobId(), identity, lease.generation(), "SUCCEEDED", null, null);
        return Verdict.SUCCEEDED;
    }

    /**
     * The scan requester's standing, re-read under the same policy the API applied: an enabled account
     * with the global ADMIN role, and nothing less.
     */
    private boolean requesterStillAdmin(long requesterId) {
        List<Boolean> rows = jdbc.query("""
                SELECT enabled, global_role FROM app_users WHERE id = ?
                """, (rs, rowNum) -> rs.getBoolean("enabled") && "ADMIN".equals(rs.getString("global_role")),
                requesterId);
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
    }

    /**
     * Registers or refreshes one discovered application under its root. The (root_id, path_hash) pair is
     * the identity, so a repeated scan refreshes the same row - metadata rewritten, scan state stamped,
     * optimistic version bumped - instead of duplicating it. An archived project is left exactly as it was:
     * a scan never resurrects what an operator removed.
     */
    private Stored storeProject(long jobId, long rootId, ProjectDirectoryScanner.DiscoveredProject project) {
        String pathHash = RootPathPolicy.sha256(project.relativePath());
        List<Boolean> existing = jdbc.query("""
                SELECT archived FROM projects WHERE root_id = ? AND path_hash = ?
                """, (rs, rowNum) -> rs.getBoolean("archived"), rootId, pathHash);
        if (existing.isEmpty()) {
            try {
                jdbc.update("""
                        INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem, framework,
                            description, detected_version, git_branch, archived, scan_status, last_scanned_at,
                            version)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, b'0', 'SUCCEEDED', CURRENT_TIMESTAMP(6), 0)
                        """, rootId, project.name(), project.relativePath(), pathHash, project.ecosystem(),
                        project.framework(), project.description(), project.detectedVersion(),
                        project.gitBranch());
                logProject(jobId, "registered", project);
                return Stored.REGISTERED;
            } catch (DataIntegrityViolationException race) {
                // A concurrent scan of the same root registered this path first; refreshing its row is the
                // same work this scan would have done.
                existing = List.of(Boolean.FALSE);
            }
        }
        if (Boolean.TRUE.equals(existing.get(0))) {
            logs.append(jobId, "# skipped archived project (" + project.relativePath() + ")\n");
            return Stored.ARCHIVED;
        }
        if (refreshProject(rootId, pathHash, project) == 0) {
            // The row was archived between the read and the refresh; it is still not resurrected.
            logs.append(jobId, "# skipped archived project (" + project.relativePath() + ")\n");
            return Stored.ARCHIVED;
        }
        logProject(jobId, "refreshed", project);
        return Stored.REFRESHED;
    }

    /** One metadata refresh of an existing, non-archived project row, bumping its optimistic version. */
    private int refreshProject(long rootId, String pathHash, ProjectDirectoryScanner.DiscoveredProject project) {
        return jdbc.update("""
                UPDATE projects SET name = ?, ecosystem = ?, framework = ?, description = ?, detected_version = ?,
                    git_branch = ?, scan_status = 'SUCCEEDED', last_scanned_at = CURRENT_TIMESTAMP(6),
                    version = version + 1
                WHERE root_id = ? AND path_hash = ? AND archived = b'0'
                """, project.name(), project.ecosystem(), project.framework(), project.description(),
                project.detectedVersion(), project.gitBranch(), rootId, pathHash);
    }

    /** One line of scan bookkeeping plus the script candidates, which are recorded but never executed. */
    private void logProject(long jobId, String verb, ProjectDirectoryScanner.DiscoveredProject project) {
        logs.append(jobId, "# " + verb + " project " + project.relativePath() + " (" + project.ecosystem()
                + (project.framework() == null ? "" : " / " + project.framework()) + ")\n");
        for (String candidate : project.candidateScripts()) {
            logs.append(jobId, "#   candidate script: " + candidate.replace('\n', ' ').replace('\r', ' ') + "\n");
        }
    }

    /** The newest instance for the target that is not recorded as stopped, with its recorded process identity. */
    private InstanceIdentity latestOpenInstance(long projectId, long targetId) {
        // Read through an explicit row mapper: the driver hands back LocalDateTime for DATETIME through
        // generic map access, and this row describes a process identity that must not be mistyped.
        List<InstanceIdentity> rows = jdbc.query("""
                SELECT id, pid, process_started_at, host_boot_id FROM service_instances
                WHERE project_id = ? AND target_id = ? AND status <> 'STOPPED'
                ORDER BY id DESC LIMIT 1
                """, (rs, rowNum) -> {
            long pid = rs.getLong("pid");
            Long recordedPid = rs.wasNull() ? null : pid;
            Timestamp startedAt = rs.getTimestamp("process_started_at");
            return new InstanceIdentity(rs.getLong("id"), recordedPid,
                    startedAt == null ? null : startedAt.toInstant(), rs.getString("host_boot_id"));
        }, projectId, targetId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The frozen probe configuration of one health check job. */
    private HealthFields readHealthFields(Object payload) {
        try {
            JsonNode node = json.readTree((String) payload);
            return new HealthFields(node.path("port").asInt(0), node.path("healthPath").asText(null),
                    node.path("healthTimeoutSeconds").asInt(0));
        } catch (RuntimeException unreadable) {
            return new HealthFields(0, null, 0);
        }
    }

    /** Spawns the child for one plan, streaming output to the job log and honouring cancellation. */
    private ProcessRunner.Outcome spawn(JobLeaseService.Claimed lease, JobExecutionPlan plan) {
        // Cancellation never targets anything but this child, and only while the process runs below.
        return processes.run(plan.command(), plan.workingDirectory(), plan.environment(), plan.timeout(),
                text -> logs.append(lease.jobId(), text),
                () -> cancelRequestedSafely(lease.jobId()),
                started -> logs.append(lease.jobId(), "# pid " + started.pid() + " started "
                        + (started.startedAt() == null ? "unknown" : started.startedAt()) + "\n"));
    }

    /**
     * One terminal judgment for a spawned process, shared by every job type that runs a child. A process
     * that could not be confirmed stopped is frozen as UNKNOWN, and a write-back that no longer holds its
     * lease never overwrites the newer outcome.
     */
    private Settlement settleProcess(String identity, JobLeaseService.Claimed lease, ProcessRunner.Outcome outcome) {
        if (!outcome.stoppedForCertain() && (outcome.timedOut() || outcome.cancelled())) {
            boolean frozen = leases.freeze(lease.jobId(), identity, lease.generation(), outcome.failureCode());
            logs.append(lease.jobId(), "# not confirmed stopped; recorded UNKNOWN\n");
            return new Settlement(Verdict.FROZEN, "UNKNOWN", outcome.failureCode(), frozen);
        }
        if (outcome.cancelled()) {
            logs.append(lease.jobId(), "# cancelled after the process was confirmed stopped\n");
            boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "CANCELLED", null,
                    "CANCELLED");
            return new Settlement(Verdict.FAILED, "CANCELLED", "CANCELLED", written);
        }
        if (outcome.timedOut()) {
            boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "TIMED_OUT", null,
                    "TIMED_OUT");
            return new Settlement(Verdict.FAILED, "TIMED_OUT", "TIMED_OUT", written);
        }
        if (!outcome.started()) {
            boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null,
                    outcome.failureCode());
            return new Settlement(Verdict.FAILED, "FAILED", outcome.failureCode(), written);
        }
        boolean success = outcome.succeeded();
        boolean written = success
                ? leases.finish(lease.jobId(), identity, lease.generation(), "SUCCEEDED", outcome.exitCode(), null)
                : leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", outcome.exitCode(),
                        "NONZERO_EXIT");
        return new Settlement(written ? (success ? Verdict.SUCCEEDED : Verdict.FAILED) : Verdict.FROZEN,
                success ? "SUCCEEDED" : "FAILED", success ? null : "NONZERO_EXIT", written);
    }

    /**
     * The manifest digest of the pinned build version, or null when its approval no longer stands. The
     * joined approval row is the authority here, never the mutable head pointer on the script.
     */
    private String buildSourceRevision(long projectId, long buildVersionId) {
        try {
            return jdbc.queryForObject("""
                    SELECT v.manifest_digest FROM script_versions v
                    JOIN project_scripts s ON s.id = v.script_id
                    WHERE v.id = ? AND v.project_id = ?
                        AND v.kind = 'COMMAND' AND v.sensitive_category = 'DEPLOY'
                        AND s.enabled = b'1' AND s.archived = b'0'
                    """, String.class, buildVersionId, projectId);
        } catch (EmptyResultDataAccessException withdrawn) {
            return null;
        }
    }

    /** The deployment-only payload fields the process plan does not carry: label and frozen artifact path. */
    private DeployFields readDeployFields(Object payload) {
        try {
            JsonNode node = json.readTree((String) payload);
            return new DeployFields(node.path("version").asText(null), node.path("artifactPath").asText(null));
        } catch (RuntimeException unreadable) {
            return new DeployFields(null, null);
        }
    }

    /** The exact release a rollback must restore, as frozen at enqueue time; anything else is refused. */
    private Long readRollbackReleaseId(Object payload) {
        String releaseId;
        try {
            releaseId = json.readTree((String) payload).path("releaseId").asText(null);
        } catch (RuntimeException unreadable) {
            return null;
        }
        if (releaseId == null || !releaseId.matches("[1-9][0-9]{0,18}")) {
            return null;
        }
        try {
            return Long.parseLong(releaseId);
        } catch (NumberFormatException overflow) {
            return null;
        }
    }

    /** The exact instance a stop must stop, as frozen at enqueue time; anything else is refused. */
    private Long readStopInstanceId(Object payload) {
        String instanceId;
        try {
            instanceId = json.readTree((String) payload).path("instanceId").asText(null);
        } catch (RuntimeException unreadable) {
            return null;
        }
        if (instanceId == null || !instanceId.matches("[1-9][0-9]{0,18}")) {
            return null;
        }
        try {
            return Long.parseLong(instanceId);
        } catch (NumberFormatException overflow) {
            return null;
        }
    }

    /** A pre-spawn refusal: the job is failed, and its deployment record follows only if that write held. */
    private Verdict refuseDeploy(String identity, JobLeaseService.Claimed lease, String errorCode) {
        boolean written = leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, errorCode);
        if (written) {
            syncDeployment(lease.jobId(), "FAILED", errorCode);
        }
        return Verdict.FAILED;
    }

    /** A pre-signal refusal: the job is failed and the instance row is left exactly as it was. */
    private Verdict refuseStop(String identity, JobLeaseService.Claimed lease, String errorCode) {
        leases.finish(lease.jobId(), identity, lease.generation(), "FAILED", null, errorCode);
        return Verdict.FAILED;
    }

    /** Deployment bookkeeping follows a confirmed job write-back only; a stale holder never touches it. */
    private void syncDeployment(long jobId, String status, String errorCode) {
        jdbc.update("""
                UPDATE deployments SET status = ?, finished_at = CURRENT_TIMESTAMP(6), error_code = ?
                WHERE job_id = ?
                """, status, errorCode, jobId);
    }

    /**
     * Publishes the built artifact as a verified immutable release and returns its id. Refusals stay
     * explicit: a label already registered for the target, a missing or empty artifact, a key collision in
     * the store, and an unconfigured store each refuse publication instead of half-registering it.
     */
    private long publishRelease(long jobId, long projectId, long targetId, long buildVersionId, Long startVersionId,
                                long configVersionId, DeployFields fields, Path projectDirectory,
                                String sourceRevision) {
        Integer sameLabel = jdbc.queryForObject("""
                SELECT COUNT(*) FROM releases WHERE target_id = ? AND version_label = ?
                """, Integer.class, targetId, fields.version());
        if (sameLabel != null && sameLabel > 0) {
            throw new DomainException(409, "RELEASE_EXISTS",
                    "A release with this label already exists for the target.");
        }
        Path artifact = realArtifact(projectDirectory, fields.artifactPath());
        ArtifactStore.Stored stored = artifacts.store(projectId, targetId, fields.version(), jobId, artifact);
        try {
            jdbc.update("""
                    INSERT INTO releases (project_id, target_id, version_label, source_revision, artifact_digest,
                        storage_key, build_script_version_id, start_script_version_id, config_version_id, verified,
                        created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, b'1', CURRENT_TIMESTAMP(6))
                    """, projectId, targetId, fields.version(), sourceRevision, stored.digest(), stored.storageKey(),
                    buildVersionId, startVersionId, configVersionId);
        } catch (DataIntegrityViolationException race) {
            // The unique (target_id, version_label) is the authority: two builders of one label cannot both publish.
            throw new DomainException(409, "RELEASE_EXISTS",
                    "A release with this label already exists for the target.");
        }
        // Read back the row just inserted under the same uniqueness that guarded the insert.
        return jdbc.queryForObject("""
                SELECT id FROM releases WHERE project_id = ? AND target_id = ? AND version_label = ?
                """, Long.class, projectId, targetId, fields.version());
    }

    /**
     * Resolves the declared artifact inside the project directory. A missing, empty or escaping path is a
     * refusal, never a partially verifiable release: real paths are compared so a symlink cannot leave the
     * registered root, and a zero-byte file is not a real artifact.
     */
    private Path realArtifact(Path projectDirectory, String artifactPath) {
        try {
            Path root = projectDirectory.toRealPath();
            Path candidate = root.resolve(artifactPath).normalize();
            if (!candidate.startsWith(root)) {
                throw missingArtifact();
            }
            Path real = candidate.toRealPath();
            if (!real.startsWith(root) || !Files.isRegularFile(real) || Files.size(real) == 0) {
                throw missingArtifact();
            }
            return real;
        } catch (IOException missing) {
            throw missingArtifact();
        }
    }

    private static DomainException missingArtifact() {
        return new DomainException(409, "ARTIFACT_MISSING",
                "The declared artifact is missing, empty or not a regular file inside the project.");
    }

    /** The script approval must still stand when the work is actually claimed. */
    private boolean scriptStillRunnable(Object scriptId) {
        if (scriptId == null) {
            return false;
        }
        Boolean runnable = jdbc.queryForObject("""
                SELECT enabled AND NOT archived FROM project_scripts WHERE id = ?
                """, Boolean.class, ((Number) scriptId).longValue());
        return Boolean.TRUE.equals(runnable);
    }

    /**
     * The requester's authorization for this target, re-read with plain SQL under the same project policy
     * the API applied when it accepted the job: an enabled account and, for a member, the role and the
     * DEPLOY capability of the target's environment. An approval withdrawn after enqueue - a disabled
     * account, removed membership, downgraded role or revoked capability - no longer allows the job, and a
     * production target always needs DEPLOY_PROD specifically.
     */
    private boolean requesterStillAuthorized(long projectId, long targetId, long requesterId) {
        List<String> environments = jdbc.queryForList("""
                SELECT environment FROM deployment_targets WHERE id = ? AND project_id = ?
                """, String.class, targetId, projectId);
        if (environments.isEmpty()) {
            // The target itself is gone: nothing may be executed against it any more.
            return false;
        }
        ProjectAction action = "PRODUCTION".equals(environments.get(0))
                ? ProjectAction.DEPLOY_PROD : ProjectAction.DEPLOY_NONPROD;
        return requesterAllows(projectId, requesterId, action);
    }

    /**
     * A stop re-reads the same facts under the same project policy the API applied, but against STOP:
     * stopping is run control, not a deploy, so no deploy capability is required - the ordinary operator
     * role is enough, and a revocation is refused exactly like a deploy's would be.
     */
    private boolean requesterStillAuthorizedToStop(long projectId, long requesterId) {
        return requesterAllows(projectId, requesterId, ProjectAction.STOP);
    }

    /** The requester facts of one project, re-read fresh for every claim and judged against one action. */
    private boolean requesterAllows(long projectId, long requesterId, ProjectAction action) {
        List<RequesterFacts> facts = jdbc.query("""
                SELECT u.enabled, u.global_role, m.project_role, c.capability
                FROM app_users u
                LEFT JOIN project_members m ON m.project_id = ? AND m.user_id = u.id
                LEFT JOIN project_member_capabilities c ON c.member_id = m.id
                WHERE u.id = ?
                """, (rs, rowNum) -> new RequesterFacts(rs.getBoolean("enabled"), rs.getString("global_role"),
                rs.getString("project_role"), rs.getString("capability")), projectId, requesterId);
        if (facts.isEmpty()) {
            // The account is gone, so nothing that was once granted still stands.
            return false;
        }
        RequesterFacts first = facts.get(0);
        Set<Capability> granted = facts.stream().map(RequesterFacts::capability).filter(Objects::nonNull)
                .map(Capability::valueOf).collect(Collectors.toUnmodifiableSet());
        ProjectRole role = first.projectRole() == null ? null : ProjectRole.valueOf(first.projectRole());
        return new ProjectAccess(first.enabled(), "ADMIN".equals(first.globalRole()), role, granted).allows(action);
    }

    /**
     * The cancel flag is a hint, not a verdict: when the database cannot be reached the child keeps running
     * and the loop reports the error afterwards, instead of abandoning a live process that nobody would then
     * reap, cancel or verify.
     */
    private boolean cancelRequestedSafely(long jobId) {
        try {
            return Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT cancel_requested FROM execution_jobs WHERE id = ?", Boolean.class, jobId));
        } catch (DataAccessException unreachable) {
            return false;
        }
    }

    /** Only variables explicitly named by the operator are offered to a child. */
    private Map<String, String> baselineEnvironment() {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("PATH", properties.baselinePath());
        for (String name : properties.allowedEnvironmentNames()) {
            String value = System.getenv(name);
            if (value != null) {
                environment.put(name, value);
            }
        }
        return environment;
    }

    private JobExecutionPlan.Payload readPayload(Object payload) {
        try {
            JsonNode node = json.readTree((String) payload);
            List<String> argv = new ArrayList<>();
            node.path("argv").forEach(argument -> argv.add(argument.asText()));
            return new JobExecutionPlan.Payload(node.path("executable").asText(null), argv,
                    node.path("cwdRelativePath").asText("."), node.path("timeoutSeconds").asInt(0), Map.of());
        } catch (RuntimeException unreadable) {
            return new JobExecutionPlan.Payload(null, List.of(), ".", 0, Map.of());
        }
    }

    private Path projectDirectoryOf(Long projectId) {
        if (projectId == null) {
            throw new IllegalStateException("A command job always has a project.");
        }
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT p.relative_path, r.canonical_path FROM projects p
                JOIN project_roots r ON r.id = p.root_id WHERE p.id = ?
                """, projectId);
        return Path.of((String) row.get("canonical_path")).resolve((String) row.get("relative_path"));
    }

    private String requireIdentity() {
        if (properties.identity().isBlank()) {
            throw new IllegalStateException("apphub.runner.identity is required to lease work.");
        }
        return properties.identity();
    }

    /** The verdict of one settled process, plus the exact status written back for related-row syncing. */
    private record Settlement(Verdict verdict, String status, String errorCode, boolean written) {
    }

    /** Deployment-only payload fields read alongside the process plan. */
    private record DeployFields(String version, String artifactPath) {
    }

    /** The immutable release row a rollback restores, with the artifact identity it must still match. */
    private record ReleaseRecord(String label, String artifactDigest, String storageKey, boolean verified) {
    }

    /** The registered probe destination frozen into one health check job. */
    private record HealthFields(int port, String healthPath, int timeoutSeconds) {

        boolean valid() {
            return HealthProbe.isValidTarget(port, healthPath, Duration.ofSeconds(timeoutSeconds));
        }
    }

    /** The authorization facts of one deploy requester, read fresh for every claim. */
    private record RequesterFacts(boolean enabled, String globalRole, String projectRole, String capability) {
    }

    /** The recorded process identity of one service instance row. */
    private record InstanceIdentity(long id, Long pid, Instant processStartedAt, String hostBootId) {
    }

    /** The lifecycle and recorded process identity of the exact instance one stop names. */
    private record StopInstanceRecord(long id, String status, Long pid, Instant processStartedAt,
                                      String hostBootId) {
    }

    /** The registered root one scan walks, re-read at claim time. */
    private record RootRecord(String canonicalPath, boolean enabled) {
    }

    /** What one discovered application did to the registry, for the scan summary. */
    private enum Stored {
        REGISTERED, REFRESHED, ARCHIVED
    }

    public enum Verdict {
        SUCCEEDED, FAILED, FROZEN, UNSUPPORTED
    }

    public record PassReport(int claimed, List<Long> succeeded, List<Long> failed, List<Long> frozen,
                             List<Long> unsupported) {

        public boolean clean() {
            return claimed == succeeded.size();
        }
    }
}
