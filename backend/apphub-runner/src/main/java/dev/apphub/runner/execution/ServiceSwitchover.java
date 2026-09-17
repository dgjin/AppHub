package dev.apphub.runner.execution;

import dev.apphub.core.execution.HealthProbe;
import dev.apphub.core.execution.JobLogStore;
import dev.apphub.core.execution.ManagedProcessStopper;
import dev.apphub.core.execution.ManagedProcessVerifier;
import dev.apphub.core.release.TargetLeaseService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The short-stop switchover of one target, run only after the build produced a verified release and while
 * this job holds the target's execution lease. Everything needed is resolved first - the new release's
 * start plan, the previous release's start plan for recovery, the runner's registration - and only then is
 * the old managed instance stopped, with its exit confirmed before anything new starts. The new instance
 * is probed for real until it answers UP or the target's health budget runs out; the active pointer moves
 * only after that confirmation. A failed new release is stopped and the previous release is restarted; a
 * stop that cannot be confirmed, a pointer that moved under the confirmation, or a failed recovery freezes
 * the target instead of reporting any kind of success. Downtime is measured from the last confirmed stop
 * to the confirmed healthy moment and is kept in the job log. A rollback runs this identical switch with a
 * historical release - entering from QUEUED instead of BUILDING - so restoring an old artifact is gated by
 * the same confirmed-stop and real-health rules as a fresh deploy.
 */
public final class ServiceSwitchover {
    /** Parameters bind at enqueue time; a start element containing a placeholder is simply omitted. */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_.-]*)}");
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);
    private static final Duration SINGLE_PROBE_BUDGET = Duration.ofSeconds(2);
    private static final long MINIMUM_PROBE_WINDOW_MILLIS = 500;

    private final JdbcTemplate jdbc;
    private final JobLogStore logs;
    private final ServiceLauncher launcher;
    private final HealthProbe probes;
    private final TargetLeaseService targetLeases;
    private final ObjectMapper json;

    public ServiceSwitchover(JdbcTemplate jdbc, JobLogStore logs, ServiceLauncher launcher, HealthProbe probes,
                             TargetLeaseService targetLeases, ObjectMapper json) {
        this.jdbc = jdbc;
        this.logs = logs;
        this.launcher = launcher;
        this.probes = probes;
        this.targetLeases = targetLeases;
        this.json = json;
    }

    /** The outcome of one switchover attempt; each case names exactly what the target was left in. */
    public sealed interface Result permits Switched, Recovered, FailedNoRecovery, RefusedBeforeStop, Frozen {
    }

    /** The new release is healthy and the active pointer has moved; downtime was measured. */
    public record Switched(long instanceId, long downtimeMillis) implements Result {
    }

    /** The new release failed and the previous release was restarted and became healthy again. */
    public record Recovered(String failureCode, long downtimeMillis) implements Result {
    }

    /** The new release failed and there was no previous release to restart. */
    public record FailedNoRecovery(String failureCode) implements Result {
    }

    /** Refused before stopping anything: the running instance was left untouched. */
    public record RefusedBeforeStop(String failureCode) implements Result {
    }

    /** Unconfirmed or contradictory state: the target must stay frozen under this lease. */
    public record Frozen(String failureCode) implements Result {
    }

    public Result run(long jobId, long projectId, long targetId, long releaseId, String runnerIdentity,
                      Map<String, String> baselineEnvironment) {
        return switchToRelease(jobId, projectId, targetId, releaseId, runnerIdentity, baselineEnvironment,
                "BUILDING", "switching to release ");
    }

    /**
     * The rollback entry point: the identical short-stop switch, but the deployment row is still QUEUED
     * because a rollback has no build phase to pass through, and the log names the restore as such. The
     * release being restored is itself re-verified by the caller before this is ever invoked.
     */
    public Result runRollback(long jobId, long projectId, long targetId, long releaseId, String runnerIdentity,
                              Map<String, String> baselineEnvironment) {
        return switchToRelease(jobId, projectId, targetId, releaseId, runnerIdentity, baselineEnvironment,
                "QUEUED", "rolling back to release ");
    }

    private Result switchToRelease(long jobId, long projectId, long targetId, long releaseId, String runnerIdentity,
                                   Map<String, String> baselineEnvironment, String fromStatus, String action) {
        TargetSettings target = readTarget(projectId, targetId);
        if (target == null) {
            return new RefusedBeforeStop("TARGET_NOT_FOUND");
        }
        if (!"LOCAL_PROCESS".equals(target.driver())) {
            return new RefusedBeforeStop("DRIVER_UNSUPPORTED");
        }
        if (!HealthProbe.isValidTarget(target.port(), target.healthPath(),
                Duration.ofSeconds(target.healthTimeoutSeconds()))) {
            return new RefusedBeforeStop("HEALTH_TARGET_INVALID");
        }
        Path projectDirectory;
        try {
            projectDirectory = projectDirectoryOf(projectId);
        } catch (RuntimeException missing) {
            return new RefusedBeforeStop("PROJECT_DIRECTORY_MISSING");
        }
        Plan newPlan = startPlan(projectId, targetId, releaseId, projectDirectory, baselineEnvironment);
        if (!newPlan.planned()) {
            logs.append(jobId, "# refused before stopping anything: " + newPlan.failureCode() + "\n");
            return new RefusedBeforeStop(newPlan.failureCode());
        }
        // The recovery target is resolved before anything stops: a release that cannot be restarted is
        // exactly what the prepare-then-stop rule forbids stopping for.
        Long previousReleaseId = target.activeReleaseId();
        Plan previousPlan = null;
        if (previousReleaseId != null) {
            previousPlan = startPlan(projectId, targetId, previousReleaseId, projectDirectory, baselineEnvironment);
            if (!previousPlan.planned()) {
                logs.append(jobId, "# refused before stopping anything: PREVIOUS_RELEASE_UNRECOVERABLE\n");
                return new RefusedBeforeStop("PREVIOUS_RELEASE_UNRECOVERABLE");
            }
        }
        Long runnerId = runnerNumericId(runnerIdentity);
        if (runnerId == null) {
            logs.append(jobId, "# refused before stopping anything: RUNNER_NOT_REGISTERED\n");
            return new RefusedBeforeStop("RUNNER_NOT_REGISTERED");
        }
        int starting = jdbc.update("""
                UPDATE deployments SET status = 'STARTING', previous_release_id = ?, release_id = ?,
                    started_at = COALESCE(started_at, CURRENT_TIMESTAMP(6))
                WHERE job_id = ? AND status = ?
                """, previousReleaseId, releaseId, jobId, fromStatus);
        if (starting == 0) {
            return new RefusedBeforeStop("DEPLOYMENT_STATE_MOVED");
        }
        logs.append(jobId, "# " + action + newPlan.label() + " (" + releaseId + ")\n");

        Instant stoppedAt = null;
        for (InstanceRecord old : openInstances(projectId, targetId)) {
            jdbc.update("""
                    UPDATE service_instances SET desired_state = 'STOPPED', status = 'STOPPING', observed_at = ?
                    WHERE id = ? AND status <> 'STOPPED'
                    """, Timestamp.from(Instant.now()), old.id());
            ManagedProcessStopper.Result stop = ManagedProcessStopper.stop(old.pid(), old.processStartedAt(),
                    old.hostBootId());
            if (!stop.confirmed()) {
                jdbc.update("""
                        UPDATE service_instances SET status = 'UNKNOWN', observed_at = ? WHERE id = ?
                        """, Timestamp.from(Instant.now()), old.id());
                logs.append(jobId, "# old instance " + old.id() + " not confirmed stopped (" + stop.errorCode()
                        + "); target frozen\n");
                markDeployment(jobId, "UNKNOWN", stop.errorCode());
                return new Frozen(stop.errorCode());
            }
            jdbc.update("""
                    UPDATE service_instances SET desired_state = 'STOPPED', status = 'STOPPED', observed_at = ?
                    WHERE id = ?
                    """, Timestamp.from(Instant.now()), old.id());
            logs.append(jobId, "# old instance " + old.id() + " stopped (" + stop.outcome() + ")\n");
            stoppedAt = Instant.now();
        }

        ServiceLauncher.Outcome launched = launcher.launch(newPlan.plan().command(),
                newPlan.plan().workingDirectory(), newPlan.plan().environment(), logs.fileOf(jobId));
        if (!launched.ok()) {
            logs.append(jobId, "# new release did not start: " + launched.failureCode() + "\n");
            return recover(jobId, projectId, targetId, runnerId, target, previousPlan, previousReleaseId,
                    launched.failureCode(), stoppedAt, baselineEnvironment);
        }
        Long instanceId = recordInstance(projectId, targetId, runnerId, jobId, target.port(), launched.started());
        if (instanceId == null) {
            stopSpawned(jobId, launched.started());
            logs.append(jobId, "# the instance could not be recorded; target frozen\n");
            markDeployment(jobId, "UNKNOWN", "INSTANCE_RECORD_FAILED");
            return new Frozen("INSTANCE_RECORD_FAILED");
        }
        int verifying = jdbc.update("""
                UPDATE deployments SET status = 'VERIFYING', service_instance_id = ?
                WHERE job_id = ? AND status = 'STARTING'
                """, instanceId, jobId);
        if (verifying == 0) {
            logs.append(jobId, "# deployment state moved before verifying; target frozen\n");
            markDeployment(jobId, "UNKNOWN", "DEPLOYMENT_STATE_MOVED");
            return new Frozen("DEPLOYMENT_STATE_MOVED");
        }
        logs.append(jobId, "# instance " + instanceId + " started (pid " + launched.started().pid() + ")\n");

        HealthWait health = awaitHealthy(jobId, instanceId, target, launched.started());
        if (health.healthy()) {
            if (!targetLeases.switchActiveRelease(projectId, targetId, previousReleaseId, releaseId)) {
                logs.append(jobId, "# health confirmed but the active pointer moved; target frozen\n");
                markDeployment(jobId, "UNKNOWN", "ACTIVE_POINTER_MOVED");
                return new Frozen("ACTIVE_POINTER_MOVED");
            }
            long downtime = downtimeMillis(stoppedAt, health.healthyAt());
            logs.append(jobId, "# release " + newPlan.label() + " healthy; active pointer switched; downtime "
                    + downtime + "ms\n");
            markDeployment(jobId, "SUCCEEDED", null);
            return new Switched(instanceId, downtime);
        }
        logs.append(jobId, "# new release failed health verification: " + health.failureCode() + "\n");
        ManagedProcessStopper.Result stop = ManagedProcessStopper.stop(launched.started().pid(),
                launched.started().processStartedAt(), launched.started().hostBootId());
        if (!stop.confirmed()) {
            jdbc.update("""
                    UPDATE service_instances SET desired_state = 'STOPPED', status = 'UNKNOWN', observed_at = ?
                    WHERE id = ?
                    """, Timestamp.from(Instant.now()), instanceId);
            logs.append(jobId, "# new instance not confirmed stopped (" + stop.errorCode() + "); target frozen\n");
            markDeployment(jobId, "UNKNOWN", stop.errorCode());
            return new Frozen(stop.errorCode());
        }
        jdbc.update("""
                UPDATE service_instances SET desired_state = 'STOPPED', status = 'FAILED', health_status = 'DOWN',
                    health_checked_at = ?, health_error_code = ?, observed_at = ? WHERE id = ?
                """, Timestamp.from(Instant.now()), health.failureCode(), Timestamp.from(Instant.now()), instanceId);
        return recover(jobId, projectId, targetId, runnerId, target, previousPlan, previousReleaseId,
                health.failureCode(), stoppedAt, baselineEnvironment);
    }

    /**
     * Restores the previous release after the new one failed, with the same real health gate: only an
     * instance that actually answers UP counts as recovered, and a recovery that fails to start, fails to
     * become healthy, or cannot be confirmed stopped freezes the target.
     */
    private Result recover(long jobId, long projectId, long targetId, long runnerId, TargetSettings target,
                           Plan previousPlan, Long previousReleaseId, String failureCode, Instant stoppedAt,
                           Map<String, String> baselineEnvironment) {
        if (previousPlan == null) {
            logs.append(jobId, "# no previous release to recover; deployment failed\n");
            markDeployment(jobId, "FAILED", failureCode);
            return new FailedNoRecovery(failureCode);
        }
        logs.append(jobId, "# recovering previous release " + previousPlan.label() + " (" + previousReleaseId
                + ")\n");
        ServiceLauncher.Outcome recovery = launcher.launch(previousPlan.plan().command(),
                previousPlan.plan().workingDirectory(), previousPlan.plan().environment(), logs.fileOf(jobId));
        if (!recovery.ok()) {
            String code = "RECOVERY_" + recovery.failureCode();
            logs.append(jobId, "# recovery did not start: " + code + "; target frozen\n");
            markDeployment(jobId, "UNKNOWN", code);
            return new Frozen(code);
        }
        Long recoveryInstanceId = recordInstance(projectId, targetId, runnerId, jobId, target.port(),
                recovery.started());
        if (recoveryInstanceId == null) {
            stopSpawned(jobId, recovery.started());
            logs.append(jobId, "# the recovery instance could not be recorded; target frozen\n");
            markDeployment(jobId, "UNKNOWN", "RECOVERY_INSTANCE_RECORD_FAILED");
            return new Frozen("RECOVERY_INSTANCE_RECORD_FAILED");
        }
        logs.append(jobId, "# recovery instance " + recoveryInstanceId + " started (pid " + recovery.started().pid()
                + ")\n");
        HealthWait recoveryHealth = awaitHealthy(jobId, recoveryInstanceId, target, recovery.started());
        if (!recoveryHealth.healthy()) {
            ManagedProcessStopper.Result stop = ManagedProcessStopper.stop(recovery.started().pid(),
                    recovery.started().processStartedAt(), recovery.started().hostBootId());
            String code = "RECOVERY_" + (stop.confirmed() ? recoveryHealth.failureCode() : stop.errorCode());
            if (stop.confirmed()) {
                jdbc.update("""
                        UPDATE service_instances SET desired_state = 'STOPPED', status = 'FAILED',
                            health_status = 'DOWN', health_checked_at = ?, health_error_code = ?, observed_at = ?
                        WHERE id = ?
                        """, Timestamp.from(Instant.now()), recoveryHealth.failureCode(),
                        Timestamp.from(Instant.now()), recoveryInstanceId);
            } else {
                jdbc.update("""
                        UPDATE service_instances SET desired_state = 'STOPPED', status = 'UNKNOWN', observed_at = ?
                        WHERE id = ?
                        """, Timestamp.from(Instant.now()), recoveryInstanceId);
            }
            logs.append(jobId, "# recovery failed: " + code + "; target frozen\n");
            markDeployment(jobId, "UNKNOWN", code);
            return new Frozen(code);
        }
        long downtime = downtimeMillis(stoppedAt, recoveryHealth.healthyAt());
        logs.append(jobId, "# previous release " + previousPlan.label() + " healthy again; downtime " + downtime
                + "ms\n");
        markDeployment(jobId, "FAILED", failureCode);
        return new Recovered(failureCode, downtime);
    }

    /**
     * Probes the registered loopback path until the budget runs out. The recorded process identity is
     * re-verified before every probe, so a service that died takes its own failure code and nothing that
     * merely occupies the port can ever make this instance healthy.
     */
    private HealthWait awaitHealthy(long jobId, long instanceId, TargetSettings target,
                                    ServiceLauncher.Started started) {
        Instant deadline = Instant.now().plusSeconds(target.healthTimeoutSeconds());
        while (true) {
            ManagedProcessVerifier.State state = ManagedProcessVerifier.verify(started.pid(),
                    started.processStartedAt(), started.hostBootId());
            if (state != ManagedProcessVerifier.State.ALIVE) {
                String code = state == ManagedProcessVerifier.State.EXITED
                        ? "PROCESS_EXITED" : "PROCESS_IDENTITY_MISMATCH";
                logs.append(jobId, "# instance " + instanceId + " does not match the recorded process: " + code
                        + "\n");
                return new HealthWait(false, code, null);
            }
            Duration remaining = Duration.between(Instant.now(), deadline);
            if (remaining.toMillis() < MINIMUM_PROBE_WINDOW_MILLIS) {
                logs.append(jobId, "# health verification timed out for instance " + instanceId + "\n");
                return new HealthWait(false, "HEALTH_TIMEOUT", null);
            }
            Duration probeBudget = remaining.compareTo(SINGLE_PROBE_BUDGET) < 0 ? remaining : SINGLE_PROBE_BUDGET;
            HealthProbe.ProbeResult result = probes.probe(target.port(), target.healthPath(), probeBudget);
            InstanceObservations.recordProbe(jdbc, instanceId, result);
            logs.append(jobId, "# probe " + result.status()
                    + (result.errorCode() == null ? "" : " (" + result.errorCode() + ")") + " in "
                    + result.latencyMs() + "ms\n");
            if ("UP".equals(result.status())) {
                return new HealthWait(true, null, result.checkedAt());
            }
            try {
                Thread.sleep(POLL_INTERVAL.toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return new HealthWait(false, "SWITCH_INTERRUPTED", null);
            }
        }
    }

    /**
     * Resolves one release's start plan from its immutable rows: the release pins the exact script version,
     * and the working directory is re-anchored inside the project like every other plan.
     */
    private Plan startPlan(long projectId, long targetId, long releaseId, Path projectDirectory,
                           Map<String, String> baselineEnvironment) {
        List<ReleaseStart> releases = jdbc.query("""
                SELECT start_script_version_id, version_label FROM releases
                WHERE project_id = ? AND target_id = ? AND id = ? AND verified = b'1'
                """, (rs, rowNum) -> new ReleaseStart(rs.getLong("start_script_version_id"),
                rs.getString("version_label")), projectId, targetId, releaseId);
        if (releases.isEmpty()) {
            return new Plan(null, null, "RELEASE_UNAVAILABLE");
        }
        ReleaseStart release = releases.get(0);
        List<Map<String, Object>> scripts = jdbc.queryForList("""
                SELECT executable, args_template, cwd_relative_path, timeout_seconds FROM script_versions
                WHERE project_id = ? AND id = ? AND kind = 'SERVICE' AND sensitive_category = 'DEPLOY'
                """, projectId, release.startVersionId());
        if (scripts.isEmpty()) {
            return new Plan(null, release.label(), "START_SCRIPT_UNAVAILABLE");
        }
        Map<String, Object> script = scripts.get(0);
        List<String> argv = boundArgv((String) script.get("args_template"));
        if (argv == null) {
            return new Plan(null, release.label(), "START_SCRIPT_UNREADABLE");
        }
        JobExecutionPlan.Result planned = JobExecutionPlan.of(new JobExecutionPlan.Payload(
                (String) script.get("executable"), argv, (String) script.get("cwd_relative_path"),
                ((Number) script.get("timeout_seconds")).intValue(), Map.of()), projectDirectory,
                baselineEnvironment);
        return planned.usable()
                ? new Plan(planned.plan(), release.label(), null)
                : new Plan(null, release.label(), planned.failureCode());
    }

    /**
     * Binds the start argv template with no parameters, exactly as the build payload was bound: an
     * element containing a placeholder is omitted and every remaining element stays one argv entry.
     */
    private List<String> boundArgv(String argsTemplate) {
        try {
            List<String> argv = new ArrayList<>();
            for (JsonNode element : json.readTree(argsTemplate)) {
                String raw = element.asText();
                if (PLACEHOLDER.matcher(raw).find()) {
                    continue;
                }
                argv.add(raw);
            }
            return argv;
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private TargetSettings readTarget(long projectId, long targetId) {
        List<TargetSettings> rows = jdbc.query("""
                SELECT driver, port, health_path, health_timeout_seconds, active_release_id
                FROM deployment_targets WHERE project_id = ? AND id = ?
                """, (rs, rowNum) -> {
            String driver = rs.getString("driver");
            int port = rs.getInt("port");
            String healthPath = rs.getString("health_path");
            int timeoutSeconds = rs.getInt("health_timeout_seconds");
            long releaseId = rs.getLong("active_release_id");
            Long activeReleaseId = rs.wasNull() ? null : releaseId;
            return new TargetSettings(driver, port, healthPath, timeoutSeconds, activeReleaseId);
        }, projectId, targetId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The open instances of the target, oldest first, with the process identity recorded for each. */
    private List<InstanceRecord> openInstances(long projectId, long targetId) {
        return jdbc.query("""
                SELECT id, pid, process_started_at, host_boot_id FROM service_instances
                WHERE project_id = ? AND target_id = ? AND status <> 'STOPPED'
                ORDER BY id
                """, (rs, rowNum) -> {
            long pid = rs.getLong("pid");
            Long recordedPid = rs.wasNull() ? null : pid;
            Timestamp startedAt = rs.getTimestamp("process_started_at");
            return new InstanceRecord(rs.getLong("id"), recordedPid,
                    startedAt == null ? null : startedAt.toInstant(), rs.getString("host_boot_id"));
        }, projectId, targetId);
    }

    /** Records one spawned instance with the identity captured from the live handle, or null if refused. */
    private Long recordInstance(long projectId, long targetId, long runnerId, long jobId, int port,
                                ServiceLauncher.Started started) {
        KeyHolder keys = new GeneratedKeyHolder();
        try {
            jdbc.update(connection -> {
                PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO service_instances (project_id, target_id, job_id, runner_id, execution_token,
                            pid, process_started_at, host_boot_id, process_group_id, run_as, desired_state, status,
                            port)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RUNNING', 'STARTING', ?)
                        """, Statement.RETURN_GENERATED_KEYS);
                statement.setLong(1, projectId);
                statement.setLong(2, targetId);
                statement.setLong(3, jobId);
                statement.setLong(4, runnerId);
                statement.setString(5, "si-" + UUID.randomUUID());
                statement.setLong(6, started.pid());
                statement.setTimestamp(7, Timestamp.from(started.processStartedAt()));
                statement.setString(8, started.hostBootId());
                statement.setLong(9, started.processGroupId());
                statement.setString(10, runAs());
                statement.setInt(11, port);
                return statement;
            }, keys);
        } catch (RuntimeException refused) {
            return null;
        }
        Number key = keys.getKey();
        return key == null ? null : key.longValue();
    }

    /** Stops a just-spawned service that could not be recorded; the outcome is logged, never guessed. */
    private void stopSpawned(long jobId, ServiceLauncher.Started started) {
        ManagedProcessStopper.Result stop = ManagedProcessStopper.stop(started.pid(), started.processStartedAt(),
                started.hostBootId());
        logs.append(jobId, "# unrecorded instance stop " + stop.outcome() + "\n");
    }

    private Long runnerNumericId(String runnerIdentity) {
        try {
            return jdbc.queryForObject("SELECT id FROM runner_instances WHERE identity_key = ?", Long.class,
                    runnerIdentity);
        } catch (EmptyResultDataAccessException absent) {
            return null;
        }
    }

    private Path projectDirectoryOf(long projectId) {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT p.relative_path, r.canonical_path FROM projects p
                JOIN project_roots r ON r.id = p.root_id WHERE p.id = ?
                """, projectId);
        return Path.of((String) row.get("canonical_path")).resolve((String) row.get("relative_path"));
    }

    /** Terminal deployment bookkeeping for this switchover; a frozen outcome is written as UNKNOWN. */
    private void markDeployment(long jobId, String status, String errorCode) {
        jdbc.update("""
                UPDATE deployments SET status = ?, finished_at = CURRENT_TIMESTAMP(6), error_code = ?
                WHERE job_id = ?
                """, status, errorCode, jobId);
    }

    /** Measured from the last confirmed stop to the confirmed healthy moment; zero when nothing was stopped. */
    private static long downtimeMillis(Instant stoppedAt, Instant healthyAt) {
        if (stoppedAt == null || healthyAt == null) {
            return 0L;
        }
        return Math.max(0L, Duration.between(stoppedAt, healthyAt).toMillis());
    }

    private static String runAs() {
        String user = System.getProperty("user.name");
        return user == null || user.isBlank() ? "unknown" : user;
    }

    private record TargetSettings(String driver, int port, String healthPath, int healthTimeoutSeconds,
                                  Long activeReleaseId) {
    }

    private record Plan(JobExecutionPlan plan, String label, String failureCode) {

        boolean planned() {
            return plan != null;
        }
    }

    private record ReleaseStart(long startVersionId, String label) {
    }

    private record InstanceRecord(long id, Long pid, Instant processStartedAt, String hostBootId) {
    }

    private record HealthWait(boolean healthy, String failureCode, Instant healthyAt) {
    }
}
