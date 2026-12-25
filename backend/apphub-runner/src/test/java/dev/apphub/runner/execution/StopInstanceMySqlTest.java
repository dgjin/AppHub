package dev.apphub.runner.execution;

import dev.apphub.core.execution.HealthProbe;
import dev.apphub.core.execution.JobLeaseService;
import dev.apphub.core.execution.JobLogStore;
import dev.apphub.core.execution.JobRecoveryService;
import dev.apphub.core.execution.ManagedProcessVerifier;
import dev.apphub.core.release.ArtifactStore;
import dev.apphub.core.release.TargetLeaseService;
import dev.apphub.runner.RunnerProperties;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The runtime stop stage against real MySQL and real child processes: the exact instance named by the
 * frozen payload has its recorded process identity verified before any signal, and only a tree observed
 * gone is recorded STOPPED. An already-gone process is a stop that is already true, a reused PID is
 * confirmed without ever signalling the stranger, and a record without usable identity is never
 * signalled - it freezes the target instead of being reported stopped.
 */
@Testcontainers
class StopInstanceMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_stop_test")
            .withUsername("apphub_stop")
            .withPassword("isolated-stop-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private static final Path PROJECT_BASE = createDirectory("apphub-stop-project");
    private static final Path LOG_DIRECTORY = createDirectory("apphub-stop-logs");
    private static final Path ARTIFACT_DIRECTORY = createDirectory("apphub-stop-artifacts");

    private final ObjectMapper json = new ObjectMapper();
    private final List<Process> children = new ArrayList<>();
    private JdbcTemplate jdbc;
    private RunnerJobLoop loop;

    private static Path createDirectory(String prefix) {
        try {
            Path directory = Files.createTempDirectory(prefix).toRealPath();
            Files.createDirectories(directory.resolve("proj"));
            return directory;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare " + prefix, failure);
        }
    }

    @BeforeEach
    void setUp() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        // Only mutable work rows are cleared; version and identity fixtures are created once.
        jdbc.update("UPDATE deployment_targets SET active_job_id = NULL");
        jdbc.update("DELETE FROM service_instances");
        jdbc.update("DELETE FROM execution_jobs");
        ensureBaseFixtures();
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var leases = new JobLeaseService(jdbc, transactions, Duration.ofSeconds(30), 3);
        var logs = new JobLogStore(LOG_DIRECTORY.toString());
        var targetLeases = new TargetLeaseService(jdbc);
        var healthProbe = new HealthProbe();
        loop = new RunnerJobLoop(jdbc, leases, new JobRecoveryService(jdbc), logs,
                new ProcessRunner(), json,
                new RunnerProperties("runner-test", 30, 4, "/usr/bin:/bin", List.of(), LOG_DIRECTORY.toString(),
                        JobLogStore.DEFAULT_MAX_BYTES, ARTIFACT_DIRECTORY.toString(), ArtifactStore.DEFAULT_QUOTA_BYTES,
                        false, 5, 10),
                new ArtifactStore(ARTIFACT_DIRECTORY.toString()), targetLeases, healthProbe,
                new ServiceSwitchover(jdbc, logs, new ServiceLauncher(), healthProbe, targetLeases, json));
    }

    @AfterEach
    void stopChildren() {
        children.forEach(Process::destroyForcibly);
        children.clear();
    }

    @Test
    void aRunningInstanceIsStoppedOnlyAfterItsTreeIsObservedGone() throws Exception {
        Fixture fixture = newFixture("stop");
        Process child = startChild();
        long instanceId = runningInstance(fixture, child);
        long jobId = enqueueStop(fixture, frozenStopPayload(instanceId));

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        // The recorded process is really gone and only then is the instance recorded STOPPED.
        assertThat(child.isAlive()).isFalse();
        assertThat(jdbc.queryForMap("""
                SELECT desired_state, status FROM service_instances WHERE id = ?
                """, instanceId)).containsEntry("desired_state", "STOPPED").containsEntry("status", "STOPPED");
        assertThat(jdbc.queryForMap("SELECT status, error_code, lease_owner FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "SUCCEEDED").containsEntry("error_code", null)
                .containsEntry("lease_owner", null);
        // A confirmed stop releases the target lease so the next execution may proceed.
        assertThat(activeJobOf(fixture)).isNull();
        assertThat(readLog(jobId)).contains("instance " + instanceId + " stopped (STOPPED)");
    }

    @Test
    void anInstanceWhoseProcessAlreadyExitedIsAConfirmedStop() throws Exception {
        Fixture fixture = newFixture("exited");
        Process gone = new ProcessBuilder("/bin/sh", "-c", "exit 0").start();
        long pid = gone.pid();
        Instant recorded = gone.info().startInstant().orElseThrow();
        gone.waitFor();
        long instanceId = insertInstance(fixture, instanceJob(fixture), pid, recorded, "RUNNING");
        long jobId = enqueueStop(fixture, frozenStopPayload(instanceId));

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        // A recorded process that is already gone (or whose PID now belongs to someone else) is a stop
        // that is already true; either outcome is confirmed without signalling anything.
        assertThat(jdbc.queryForMap("SELECT desired_state, status FROM service_instances WHERE id = ?", instanceId))
                .containsEntry("desired_state", "STOPPED").containsEntry("status", "STOPPED");
        assertThat(readLog(jobId)).contains("instance " + instanceId + " stopped (ALREADY_EXITED)");
        assertThat(activeJobOf(fixture)).isNull();
    }

    @Test
    void aReusedPidIsAConfirmedStopAndTheStrangerIsNeverSignalled() throws Exception {
        Fixture fixture = newFixture("reused");
        Process child = startChild();
        Instant earlierBoot = child.info().startInstant().orElseThrow().minusSeconds(3600);
        long instanceId = runningInstance(fixture, child, earlierBoot);
        long jobId = enqueueStop(fixture, frozenStopPayload(instanceId));

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        // The recorded process is gone and its PID now belongs to a stranger: the record is confirmed
        // stopped, and the stranger was never touched.
        assertThat(child.isAlive()).isTrue();
        assertThat(jdbc.queryForMap("SELECT status FROM service_instances WHERE id = ?", instanceId))
                .containsEntry("status", "STOPPED");
        assertThat(readLog(jobId)).contains("stopped (IDENTITY_MISMATCH)");
    }

    @Test
    void anInstanceWithoutRecordedIdentityIsNeverSignalledAndFreezesTheTarget() throws Exception {
        Fixture fixture = newFixture("identityless");
        long instanceId = insertInstance(fixture, instanceJob(fixture), null, null, "STARTING");
        long jobId = enqueueStop(fixture, frozenStopPayload(instanceId));

        // The record carries no usable identity, so no process may be signalled and the stop cannot be
        // confirmed: the job freezes UNKNOWN and the target lease is kept so nobody takes the target over.
        assertThat(loop.runOnce().frozen()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "UNKNOWN").containsEntry("error_code", "STOP_IDENTITY_MISSING");
        assertThat(jdbc.queryForMap("SELECT desired_state, status FROM service_instances WHERE id = ?", instanceId))
                .containsEntry("desired_state", "STOPPED").containsEntry("status", "UNKNOWN");
        assertThat(activeJobOf(fixture)).isEqualTo(jobId);
        assertThat(readLog(jobId)).contains("not confirmed stopped (STOP_IDENTITY_MISSING); target frozen");
    }

    @Test
    void aStopOfAnAlreadyStoppedInstanceIsIdempotentSuccessWithoutTouchingTheRow() throws Exception {
        Fixture fixture = newFixture("idempotent");
        long instanceId = insertInstance(fixture, instanceJob(fixture), null, null, "STOPPED");
        long jobId = enqueueStop(fixture, frozenStopPayload(instanceId));

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        // The requested state already holds: nothing is signalled and no column of the row is rewritten.
        assertThat(jdbc.queryForMap("""
                SELECT desired_state, status, version FROM service_instances WHERE id = ?
                """, instanceId)).containsEntry("desired_state", "RUNNING").containsEntry("status", "STOPPED")
                .containsEntry("version", 0L);
        assertThat(readLog(jobId)).contains("already recorded stopped");
        assertThat(activeJobOf(fixture)).isNull();
    }

    @Test
    void aTargetBusyWithAnotherExecutionRefusesTheStopBeforeAnythingIsTouched() throws Exception {
        Fixture fixture = newFixture("busy");
        Process child = startChild();
        long instanceId = runningInstance(fixture, child);
        long holderJob = enqueueStop(fixture, frozenStopPayload(instanceId));
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('other-runner', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                ON DUPLICATE KEY UPDATE heartbeat_at = CURRENT_TIMESTAMP(6)
                """);
        jdbc.update("""
                UPDATE execution_jobs SET status = 'RUNNING', lease_owner = 'other-runner',
                    lease_until = DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 60 SECOND) WHERE id = ?
                """, holderJob);
        jdbc.update("UPDATE deployment_targets SET active_job_id = ? WHERE id = ?", holderJob, fixture.targetId());
        long contenderJob = enqueueStop(fixture, frozenStopPayload(instanceId));

        assertThat(loop.runOnce().failed()).containsExactly(contenderJob);

        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", contenderJob))
                .containsEntry("status", "FAILED").containsEntry("error_code", "TARGET_BUSY");
        // Refused before any signal: the process still runs and the instance row is untouched.
        assertThat(child.isAlive()).isTrue();
        assertThat(jdbc.queryForMap("SELECT desired_state, status FROM service_instances WHERE id = ?", instanceId))
                .containsEntry("desired_state", "RUNNING").containsEntry("status", "STARTING");
        assertThat(activeJobOf(fixture)).isEqualTo(holderJob);
        assertThat(readLog(contenderJob)).contains("refused before stopping anything: TARGET_BUSY");
    }

    @Test
    void aPayloadWithoutAnInstanceIsRefusedBeforeAnythingIsTouched() throws Exception {
        Fixture fixture = newFixture("invalid");
        long jobId = enqueueStop(fixture, "{}");

        assertThat(loop.runOnce().failed()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "STOP_PAYLOAD_INCOMPLETE");
        assertThat(readLog(jobId)).contains("refused before stopping anything: STOP_PAYLOAD_INCOMPLETE");
    }

    @Test
    void aRevokedRequesterRefusesTheStopWithTheProcessUntouched() throws Exception {
        Fixture fixture = newFixture("revoked");
        Process child = startChild();
        long instanceId = runningInstance(fixture, child);
        long jobId = enqueueStop(fixture, frozenStopPayload(instanceId));
        // The operator role is withdrawn between enqueue and claim.
        jdbc.update("UPDATE project_members SET project_role = 'VIEWER' WHERE project_id = ? AND user_id = ?",
                fixture.projectId(), requesterId());

        assertThat(loop.runOnce().failed()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "AUTHORIZATION_REVOKED");
        // The approval was revoked before the claim, so the process was never signalled.
        assertThat(child.isAlive()).isTrue();
        assertThat(jdbc.queryForMap("SELECT desired_state, status FROM service_instances WHERE id = ?", instanceId))
                .containsEntry("desired_state", "RUNNING").containsEntry("status", "STARTING");
        assertThat(readLog(jobId)).contains("refused before stopping anything: AUTHORIZATION_REVOKED");
    }

    private void ensureBaseFixtures() {
        if (!jdbc.queryForList("SELECT id FROM project_roots", Long.class).isEmpty()) {
            return;
        }
        jdbc.update("""
                INSERT INTO app_users (username, password_hash, display_name, global_role, created_at)
                VALUES ('requester', 'hash', 'Requester', 'USER', CURRENT_TIMESTAMP(6))
                """);
        jdbc.update("""
                INSERT INTO project_roots (id, name, canonical_path, path_hash, created_by)
                VALUES (1, 'Stop root', ?, SHA2(?, 256), ?)
                """, PROJECT_BASE.toString(), PROJECT_BASE.toString(), requesterId());
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('runner-test', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                """);
    }

    /** One isolated project with its approved versions, a target and an operator membership. */
    private Fixture newFixture(String tag) {
        String relativePath = "proj-" + tag;
        try {
            Files.createDirectories(PROJECT_BASE.resolve(relativePath));
        } catch (IOException unreadable) {
            throw new IllegalStateException("Unable to create the project directory", unreadable);
        }
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (1, ?, ?, SHA2(?, 256))
                """, "Stop " + tag, relativePath, relativePath);
        long projectId = jdbc.queryForObject("SELECT id FROM projects WHERE relative_path = ?", Long.class,
                relativePath);
        long buildVersionId = insertScriptVersion(projectId, "build-" + tag, "/bin/sh", "COMMAND");
        long startVersionId = insertScriptVersion(projectId, "start-" + tag, "/bin/echo", "SERVICE");
        long configVersionId = insertConfigVersion(projectId);
        jdbc.update("""
                INSERT INTO deployment_targets (project_id, environment, driver, build_script_version_id,
                    start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, version)
                VALUES (?, 'DEVELOPMENT', 'LOCAL_PROCESS', ?, ?, 'dist/app.bin', 8080, '/health', 5, 0)
                """, projectId, buildVersionId, startVersionId);
        long targetId = jdbc.queryForObject("SELECT id FROM deployment_targets WHERE project_id = ?", Long.class,
                projectId);
        // The stop requester is the project's operator: STOP is run control, not a deploy capability.
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'OPERATOR')",
                projectId, requesterId());
        return new Fixture(projectId, targetId, buildVersionId, startVersionId, configVersionId);
    }

    /** One approved script version, head-pinned, so target references stay honest. */
    private long insertScriptVersion(long projectId, String name, String executable, String kind) {
        jdbc.update("""
                INSERT INTO project_scripts (project_id, name, display_name, enabled, archived, version)
                VALUES (?, ?, ?, b'0', b'0', 0)
                """, projectId, name, name);
        long scriptId = jdbc.queryForObject("SELECT id FROM project_scripts WHERE project_id = ? AND name = ?",
                Long.class, projectId, name);
        jdbc.update("""
                INSERT INTO script_versions (project_id, script_id, version_no, executable, args_template,
                    parameter_schema, cwd_relative_path, kind, sensitive_category, timeout_seconds, manifest_digest,
                    storage_key, created_by, created_at)
                VALUES (?, ?, 1, ?, '[]',
                    '{"type":"object","properties":{},"required":[],"additionalProperties":false}',
                    '.', ?, 'DEPLOY', 60, SHA2(?, 256), 'k', ?, CURRENT_TIMESTAMP(6))
                """, projectId, scriptId, executable, kind, name, requesterId());
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions WHERE project_id = ? AND script_id = ?",
                Long.class, projectId, scriptId);
        jdbc.update("""
                UPDATE project_scripts SET current_version_id = ?, enabled = b'1', version = version + 1
                WHERE id = ?
                """, versionId, scriptId);
        return versionId;
    }

    private long insertConfigVersion(long projectId) {
        jdbc.update("""
                INSERT INTO project_configs (project_id, relative_path, path_hash, version)
                VALUES (?, '.env', SHA2('.env', 256), 0)
                """, projectId);
        long configId = jdbc.queryForObject("SELECT id FROM project_configs WHERE project_id = ?", Long.class,
                projectId);
        jdbc.update("""
                INSERT INTO config_versions (project_id, config_id, version_no, content_digest, storage_key,
                    created_by, created_at)
                VALUES (?, ?, 1, SHA2('content', 256), 'k', ?, CURRENT_TIMESTAMP(6))
                """, projectId, configId, requesterId());
        long versionId = jdbc.queryForObject("SELECT id FROM config_versions WHERE project_id = ? AND config_id = ?",
                Long.class, projectId, configId);
        jdbc.update("UPDATE project_configs SET current_version_id = ?, version = version + 1 WHERE id = ?",
                versionId, configId);
        return versionId;
    }

    /**
     * The deployment job that once created the instance: the schema pairs a service instance with the
     * deployment job it belongs to, so a fixture instance needs that real row and not a synthetic one.
     */
    private long instanceJob(Fixture fixture) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, ?, ?, 'DEPLOY', 'SUCCEEDED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-stop',
                    CURRENT_TIMESTAMP(6))
                """, fixture.projectId(), fixture.targetId(), fixture.buildVersionId(), fixture.startVersionId(),
                fixture.configVersionId(), requesterId(), "project:" + fixture.projectId(),
                "deploy-" + System.nanoTime(), "instance-job");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private long runningInstance(Fixture fixture, Process child) {
        return runningInstance(fixture, child, child.info().startInstant().orElseThrow());
    }

    /** An instance whose recorded process identity matches the live child, opened in STARTING. */
    private long runningInstance(Fixture fixture, Process child, Instant recordedStartedAt) {
        return insertInstance(fixture, instanceJob(fixture), child.pid(), recordedStartedAt, "STARTING");
    }

    /** One instance row with its recorded process identity; a null pid means no identity at all. */
    private long insertInstance(Fixture fixture, long jobId, Long pid, Instant processStartedAt, String status) {
        String hostBootId = pid == null ? null : ManagedProcessVerifier.currentBootId().orElse("macos-dev-boot");
        jdbc.update("""
                INSERT INTO service_instances (project_id, target_id, job_id, runner_id, execution_token, pid,
                    process_started_at, host_boot_id, process_group_id, run_as, desired_state, status, port,
                    observed_at, health_status, version)
                VALUES (?, ?, ?, (SELECT id FROM runner_instances WHERE identity_key = 'runner-test'), ?, ?, ?, ?, ?,
                    'tester', 'RUNNING', ?, (SELECT port FROM deployment_targets WHERE id = ?),
                    CURRENT_TIMESTAMP(6), 'UNKNOWN', 0)
                """, fixture.projectId(), fixture.targetId(), jobId, "token-" + System.nanoTime(), pid,
                pid == null ? null : Timestamp.from(processStartedAt), hostBootId, pid, status, fixture.targetId());
        return jdbc.queryForObject("SELECT MAX(id) FROM service_instances", Long.class);
    }

    /** One queued stop whose payload freezes the exact instance it names. */
    private long enqueueStop(Fixture fixture, String payload) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, 'STOP', 'QUEUED', ?, ?, ?, ?, SHA2(?, 256), 'trace-stop',
                    CURRENT_TIMESTAMP(6))
                """, fixture.projectId(), fixture.targetId(), payload, requesterId(),
                "project:" + fixture.projectId(), "stop-" + System.nanoTime(), "stop");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private String frozenStopPayload(long instanceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("instanceId", Long.toString(instanceId));
        return json.writeValueAsString(payload);
    }

    private Process startChild() throws IOException {
        Process child = new ProcessBuilder("/bin/sleep", "30").start();
        children.add(child);
        return child;
    }

    private Long activeJobOf(Fixture fixture) {
        return jdbc.queryForObject("SELECT active_job_id FROM deployment_targets WHERE id = ?", Long.class,
                fixture.targetId());
    }

    private String readLog(long jobId) {
        try {
            return Files.readString(LOG_DIRECTORY.resolve(jobId + ".log"));
        } catch (IOException unreadable) {
            throw new IllegalStateException("No log for job " + jobId, unreadable);
        }
    }

    private long requesterId() {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
    }

    private record Fixture(long projectId, long targetId, long buildVersionId, long startVersionId,
                           long configVersionId) {
    }
}
