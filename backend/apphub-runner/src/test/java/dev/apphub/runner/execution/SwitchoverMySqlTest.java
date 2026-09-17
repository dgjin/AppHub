package dev.apphub.runner.execution;

import dev.apphub.core.execution.HealthProbe;
import dev.apphub.core.execution.JobLeaseService;
import dev.apphub.core.execution.JobLogStore;
import dev.apphub.core.execution.JobRecoveryService;
import dev.apphub.core.execution.ManagedProcessStopper;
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

import javax.sql.DataSource;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The short-stop switchover against real MySQL and real processes: the old managed instance is stopped
 * only after the build published a verified release and every start plan is resolvable, its exit is
 * confirmed before the new instance spawns, and the active pointer moves only behind a real health
 * answer. A new release that never becomes healthy is stopped and the previous release is restarted
 * from its own pinned version; a stop that cannot be confirmed freezes the target and keeps its lease.
 */
@Testcontainers
class SwitchoverMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_switchover_test")
            .withUsername("apphub_switch")
            .withPassword("isolated-switchover-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private static final Path PROJECT_BASE = createDirectory("apphub-switchover-base");
    private static final Path LOG_DIRECTORY = createDirectory("apphub-switchover-logs");
    private static final Path ARTIFACT_DIRECTORY = createDirectory("apphub-switchover-artifacts");
    private static final Path HEALTH_SERVER_SOURCE = TestHealthServer.writeSource(PROJECT_BASE);
    private static final String BUILD_DIGEST = "ab".repeat(32);
    private static final String BUILD_BODY = "mkdir -p dist && printf built-switchover > dist/app.bin";
    private static final Pattern DOWNTIME = Pattern.compile("downtime (\\d+)ms");

    private final ObjectMapper json = new ObjectMapper();
    private final ServiceLauncher launcher = new ServiceLauncher();
    private JdbcTemplate jdbc;
    private DataSource dataSource;
    private RunnerJobLoop loop;

    private static Path createDirectory(String prefix) {
        try {
            return Files.createTempDirectory(prefix).toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare " + prefix, failure);
        }
    }

    @BeforeEach
    void setUp() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        // Only mutable work rows are cleared: immutable versions and verified releases cannot be recreated.
        jdbc.update("UPDATE deployment_targets SET active_job_id = NULL");
        jdbc.update("DELETE FROM deployments");
        jdbc.update("DELETE FROM service_instances");
        jdbc.update("DELETE FROM execution_jobs");
        ensureBaseFixtures();
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var leases = new JobLeaseService(jdbc, transactions, Duration.ofSeconds(30), 3);
        var logs = new JobLogStore(LOG_DIRECTORY.toString());
        var targetLeases = new TargetLeaseService(jdbc);
        var healthProbe = new HealthProbe();
        loop = new RunnerJobLoop(jdbc, leases, new JobRecoveryService(jdbc), logs, new ProcessRunner(), json,
                new RunnerProperties("runner-test", 30, 4, "/usr/bin:/bin", List.of(), LOG_DIRECTORY.toString(),
                        JobLogStore.DEFAULT_MAX_BYTES, ARTIFACT_DIRECTORY.toString(), ArtifactStore.DEFAULT_QUOTA_BYTES,
                        false, 5, 10),
                new ArtifactStore(ARTIFACT_DIRECTORY.toString()), targetLeases, healthProbe,
                new ServiceSwitchover(jdbc, logs, launcher, healthProbe, targetLeases, json));
    }

    /** Every process this test recorded is stopped through its verified identity, never by name or port. */
    @AfterEach
    void stopRecordedInstances() {
        for (InstanceProcess process : jdbc.query("""
                SELECT pid, process_started_at, host_boot_id FROM service_instances
                WHERE pid IS NOT NULL AND status <> 'STOPPED'
                """, (rs, rowNum) -> new InstanceProcess(rs.getLong("pid"), rs.getTimestamp("process_started_at"),
                rs.getString("host_boot_id")))) {
            ManagedProcessStopper.stop(process.pid(), process.startedAt().toInstant(), process.bootId());
        }
    }

    @Test
    void aHealthyNewReleaseStopsTheVerifiedOldInstanceAndSwitchesBehindTheConfirmedHealth() throws Exception {
        Project project = newProject("switch", 15);
        long previousStart = healthServerVersion(project, "start-old");
        long previous = insertRelease(project, "v1.0.0", previousStart);
        jdbc.update("UPDATE deployment_targets SET active_release_id = ? WHERE id = ?", previous, project.targetId());
        long oldInstance = insertInstance(project, supportingDeployJob(project), startHealthServer(project),
                "RUNNING");
        long newStart = healthServerVersion(project, "start-new");
        long jobId = enqueueDeploy(project, "v2.0.0", newStart);

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.succeeded()).containsExactly(jobId);
        Map<String, Object> deployment = jdbc.queryForMap("""
                SELECT status, error_code, release_id, previous_release_id, service_instance_id
                FROM deployments WHERE job_id = ?
                """, jobId);
        assertThat(deployment).containsEntry("status", "SUCCEEDED").containsEntry("error_code", null)
                .containsEntry("previous_release_id", previous);
        long newRelease = ((Number) deployment.get("release_id")).longValue();
        long newInstance = ((Number) deployment.get("service_instance_id")).longValue();
        // The pointer moved only behind the confirmed health and points at the release this job built.
        assertThat(jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?",
                Long.class, project.targetId())).isEqualTo(newRelease);
        // The old instance was confirmed stopped - the live process is really gone - and the new one answers.
        assertThat(jdbc.queryForMap("SELECT desired_state, status FROM service_instances WHERE id = ?", oldInstance))
                .containsEntry("desired_state", "STOPPED").containsEntry("status", "STOPPED");
        assertThat(recordedProcessState(oldInstance)).isNotEqualTo(ManagedProcessVerifier.State.ALIVE);
        assertThat(jdbc.queryForMap("SELECT status, health_status FROM service_instances WHERE id = ?", newInstance))
                .containsEntry("status", "RUNNING").containsEntry("health_status", "UP");
        assertThat(recordedProcessState(newInstance)).isEqualTo(ManagedProcessVerifier.State.ALIVE);
        // Downtime spans the confirmed stop to the confirmed health, so a real switch measures more than zero.
        String log = readLog(jobId);
        assertThat(log).contains("# switching to release v2.0.0")
                .contains("old instance " + oldInstance + " stopped")
                .contains("healthy; active pointer switched; downtime");
        assertThat(loggedDowntime(log)).isGreaterThan(0L).isLessThan(15_000L);
        assertThat(activeJobOf(project)).isNull();
    }

    @Test
    void aNewReleaseThatNeverBecomesHealthyIsStoppedAndThePreviousReleaseComesBackHealthy() throws Exception {
        Project project = newProject("recover", 6);
        long previousStart = healthServerVersion(project, "start-old");
        long previous = insertRelease(project, "v1.0.0", previousStart);
        jdbc.update("UPDATE deployment_targets SET active_release_id = ? WHERE id = ?", previous, project.targetId());
        long oldInstance = insertInstance(project, supportingDeployJob(project), startHealthServer(project),
                "RUNNING");
        long neverHealthy = sleepVersion(project, "start-never-healthy", "60");
        long jobId = enqueueDeploy(project, "v2.0.0", neverHealthy);

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.failed()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "HEALTH_TIMEOUT");
        // The failed attempt is recorded as failed, and the pointer never moved to the new release.
        assertThat(jdbc.queryForMap("""
                SELECT status, error_code, previous_release_id FROM deployments WHERE job_id = ?
                """, jobId)).containsEntry("status", "FAILED").containsEntry("error_code", "HEALTH_TIMEOUT")
                .containsEntry("previous_release_id", previous);
        assertThat(jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?",
                Long.class, project.targetId())).isEqualTo(previous);
        assertThat(jdbc.queryForMap("SELECT status, desired_state FROM service_instances WHERE id = ?", oldInstance))
                .containsEntry("status", "STOPPED").containsEntry("desired_state", "STOPPED");
        // The new attempt is DOWN/FAILED with the measured failure, and the restarted previous release is UP.
        List<Map<String, Object>> instances = jdbc.queryForList("""
                SELECT status, health_status, health_error_code FROM service_instances
                WHERE target_id = ? ORDER BY id
                """, project.targetId());
        assertThat(instances).hasSize(3);
        assertThat(instances.get(0)).containsEntry("status", "STOPPED");
        assertThat(instances.get(1)).containsEntry("status", "FAILED").containsEntry("health_status", "DOWN")
                .containsEntry("health_error_code", "HEALTH_TIMEOUT");
        assertThat(instances.get(2)).containsEntry("status", "RUNNING").containsEntry("health_status", "UP");
        // Recovery restarted the previous release from its own pinned start version and measured the downtime.
        String log = readLog(jobId);
        assertThat(log).contains("new release failed health verification: HEALTH_TIMEOUT")
                .contains("# recovering previous release v1.0.0").contains("healthy again; downtime");
        assertThat(loggedDowntime(log)).isGreaterThan(0L);
        assertThat(activeJobOf(project)).isNull();
    }

    @Test
    void aFailedNewReleaseWithoutAPreviousReleaseFailsTheDeploymentWithoutARecovery() throws Exception {
        Project project = newProject("nofallback", 5);
        long neverHealthy = sleepVersion(project, "start-never-healthy", "60");
        long jobId = enqueueDeploy(project, "v2.0.0", neverHealthy);

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.failed()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "HEALTH_TIMEOUT");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "HEALTH_TIMEOUT");
        // Nothing was active before, so nothing is active now: no fake pointer and no left-running process.
        assertThat(jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?",
                Long.class, project.targetId())).isNull();
        Map<String, Object> instance = jdbc.queryForMap("""
                SELECT status, health_status, health_error_code FROM service_instances WHERE target_id = ?
                """, project.targetId());
        assertThat(instance).containsEntry("status", "FAILED").containsEntry("health_status", "DOWN")
                .containsEntry("health_error_code", "HEALTH_TIMEOUT");
        assertThat(readLog(jobId)).contains("no previous release to recover");
        assertThat(activeJobOf(project)).isNull();
        // The verified release was published before the switch was attempted; only the switch failed.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                project.targetId())).isEqualTo(1);
    }

    @Test
    void anUnrecoverablePreviousReleaseRefusesTheSwitchBeforeAnythingIsStopped() throws Exception {
        Project project = newProject("refused", 5);
        long brokenStart = commandVersion(project, "start-broken");
        long previous = insertRelease(project, "v1.0.0", brokenStart);
        jdbc.update("UPDATE deployment_targets SET active_release_id = ? WHERE id = ?", previous, project.targetId());
        long oldInstance = insertInstance(project, supportingDeployJob(project), startSleep(project), "RUNNING");
        long newStart = healthServerVersion(project, "start-new");
        long jobId = enqueueDeploy(project, "v2.0.0", newStart);

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.failed()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "PREVIOUS_RELEASE_UNRECOVERABLE");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "PREVIOUS_RELEASE_UNRECOVERABLE");
        // The old instance was never touched: same row state, same live process, pointer unchanged.
        assertThat(jdbc.queryForMap("""
                SELECT status, desired_state, version FROM service_instances WHERE id = ?
                """, oldInstance)).containsEntry("status", "RUNNING").containsEntry("desired_state", "RUNNING")
                .containsEntry("version", 0L);
        assertThat(recordedProcessState(oldInstance)).isEqualTo(ManagedProcessVerifier.State.ALIVE);
        assertThat(jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?",
                Long.class, project.targetId())).isEqualTo(previous);
        assertThat(readLog(jobId)).contains("refused before stopping anything: PREVIOUS_RELEASE_UNRECOVERABLE")
                .doesNotContain("# switching to release");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_instances WHERE target_id = ?", Integer.class,
                project.targetId())).isEqualTo(1);
        assertThat(activeJobOf(project)).isNull();
    }

    @Test
    void anInstanceWhoseExitCannotBeConfirmedFreezesTheTargetAndKeepsItsLease() throws Exception {
        Project project = newProject("frozen", 5);
        long oldStart = healthServerVersion(project, "start-old");
        long previous = insertRelease(project, "v1.0.0", oldStart);
        jdbc.update("UPDATE deployment_targets SET active_release_id = ? WHERE id = ?", previous, project.targetId());
        // The instance record carries no process identity at all, so no process may be signalled for it.
        long identityless = insertIdentitylessInstance(project, supportingDeployJob(project));
        long newStart = healthServerVersion(project, "start-new");
        long jobId = enqueueDeploy(project, "v2.0.0", newStart);

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.frozen()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "UNKNOWN").containsEntry("error_code", "STOP_IDENTITY_MISSING");
        assertThat(jdbc.queryForMap("""
                SELECT status, error_code, service_instance_id FROM deployments WHERE job_id = ?
                """, jobId)).containsEntry("status", "UNKNOWN").containsEntry("error_code", "STOP_IDENTITY_MISSING")
                .containsEntry("service_instance_id", null);
        assertThat(jdbc.queryForMap("SELECT status FROM service_instances WHERE id = ?", identityless))
                .containsEntry("status", "UNKNOWN");
        // Frozen: the pointer did not move, the lease is kept, and nothing new was ever spawned.
        assertThat(jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?",
                Long.class, project.targetId())).isEqualTo(previous);
        assertThat(activeJobOf(project)).isEqualTo(jobId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_instances WHERE target_id = ?", Integer.class,
                project.targetId())).isEqualTo(1);
        assertThat(readLog(jobId)).contains("not confirmed stopped (STOP_IDENTITY_MISSING); target frozen");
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
                VALUES (1, 'Switchover root', ?, SHA2(?, 256), ?)
                """, PROJECT_BASE.toString(), PROJECT_BASE.toString(), requesterId());
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('runner-test', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                """);
    }

    /** One isolated project with a target whose registered probe uses a real free loopback port. */
    private Project newProject(String tag, int healthTimeoutSeconds) throws IOException {
        String relativePath = "proj-" + tag;
        Files.createDirectories(PROJECT_BASE.resolve(relativePath));
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (1, ?, ?, SHA2(?, 256))
                """, "Switch " + tag, relativePath, relativePath);
        long projectId = jdbc.queryForObject("SELECT id FROM projects WHERE relative_path = ?", Long.class,
                relativePath);
        grantDeployCapabilities(projectId);
        long buildVersionId = insertScriptVersion(projectId, "build-" + tag, "/bin/sh",
                json.writeValueAsString(List.of("-c", BUILD_BODY)), "COMMAND");
        int port = reservedFreePort();
        long defaultStart = insertScriptVersion(projectId, "start-default-" + tag, TestHealthServer.javaExecutable(),
                json.writeValueAsString(TestHealthServer.args(HEALTH_SERVER_SOURCE, port, "/health")), "SERVICE");
        long configVersionId = insertConfigVersion(projectId);
        jdbc.update("""
                INSERT INTO deployment_targets (project_id, environment, driver, build_script_version_id,
                    start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, version)
                VALUES (?, 'DEVELOPMENT', 'LOCAL_PROCESS', ?, ?, 'dist/app.bin', ?, '/health', ?, 0)
                """, projectId, buildVersionId, defaultStart, port, healthTimeoutSeconds);
        long targetId = jdbc.queryForObject("SELECT id FROM deployment_targets WHERE project_id = ?", Long.class,
                projectId);
        return new Project(projectId, targetId, port, buildVersionId, configVersionId,
                PROJECT_BASE.resolve(relativePath));
    }

    /** One approved script version with its head pinned, exactly as the API would freeze it. */
    private long insertScriptVersion(long projectId, String name, String executable, String argsJson, String kind) {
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
                VALUES (?, ?, 1, ?, ?,
                    '{"type":"object","properties":{},"required":[],"additionalProperties":false}',
                    '.', ?, 'DEPLOY', 60, SHA2(?, 256), 'k', ?, CURRENT_TIMESTAMP(6))
                """, projectId, scriptId, executable, argsJson, kind, name, requesterId());
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions WHERE project_id = ? AND script_id = ?",
                Long.class, projectId, scriptId);
        jdbc.update("""
                UPDATE project_scripts SET current_version_id = ?, enabled = b'1', version = version + 1
                WHERE id = ?
                """, versionId, scriptId);
        return versionId;
    }

    private long healthServerVersion(Project project, String name) {
        return insertScriptVersion(project.projectId(), name, TestHealthServer.javaExecutable(),
                json.writeValueAsString(TestHealthServer.args(HEALTH_SERVER_SOURCE, project.port(), "/health")),
                "SERVICE");
    }

    private long sleepVersion(Project project, String name, String seconds) {
        return insertScriptVersion(project.projectId(), name, "/bin/sleep",
                json.writeValueAsString(List.of(seconds)), "SERVICE");
    }

    /** A version of the wrong kind: a release pinned to it can never be restarted as a service. */
    private long commandVersion(Project project, String name) {
        return insertScriptVersion(project.projectId(), name, "/bin/sh",
                json.writeValueAsString(List.of("-c", "true")), "COMMAND");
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

    /** A verified release that was live before this stage ran, pinned to its own start version. */
    private long insertRelease(Project project, String label, long startVersionId) {
        jdbc.update("""
                INSERT INTO releases (project_id, target_id, version_label, source_revision, artifact_digest,
                    storage_key, build_script_version_id, start_script_version_id, config_version_id, verified,
                    created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, b'1', CURRENT_TIMESTAMP(6))
                """, project.projectId(), project.targetId(), label, BUILD_DIGEST, "f".repeat(64),
                project.projectId() + "/" + project.targetId() + "/" + label + "/previous.bin",
                project.buildVersionId(), startVersionId, project.configVersionId());
        return jdbc.queryForObject("SELECT id FROM releases WHERE target_id = ? AND version_label = ?", Long.class,
                project.targetId(), label);
    }

    /** The deployment job that once created a fixture instance: an instance row needs its real job. */
    private long supportingDeployJob(Project project) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, ?, ?, 'DEPLOY', 'SUCCEEDED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-switch',
                    CURRENT_TIMESTAMP(6))
                """, project.projectId(), project.targetId(), project.buildVersionId(), project.buildVersionId(),
                project.configVersionId(), requesterId(), "project:" + project.projectId(),
                "support-" + System.nanoTime(), "support");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private ServiceLauncher.Started startHealthServer(Project project) {
        return startProcess(project, TestHealthServer.javaExecutable(),
                TestHealthServer.args(HEALTH_SERVER_SOURCE, project.port(), "/health"));
    }

    private ServiceLauncher.Started startSleep(Project project) {
        return startProcess(project, "/bin/sleep", List.of("300"));
    }

    /** Launches one fixture process through the same primitive a runner uses and keeps its identity. */
    private ServiceLauncher.Started startProcess(Project project, String executable, List<String> args) {
        List<String> command = new ArrayList<>();
        command.add(executable);
        command.addAll(args);
        ServiceLauncher.Outcome outcome = launcher.launch(command, project.directory(),
                Map.of("PATH", "/usr/bin:/bin"), LOG_DIRECTORY.resolve("instance-" + System.nanoTime() + ".log"));
        assertThat(outcome.ok()).as("fixture process launched (failure: " + outcome.failureCode() + ")").isTrue();
        return outcome.started();
    }

    /** One instance row with the full recorded identity of a live fixture process. */
    private long insertInstance(Project project, long jobId, ServiceLauncher.Started started, String status) {
        jdbc.update("""
                INSERT INTO service_instances (project_id, target_id, job_id, runner_id, execution_token, pid,
                    process_started_at, host_boot_id, process_group_id, run_as, desired_state, status, port,
                    observed_at, health_status, version)
                VALUES (?, ?, ?, (SELECT id FROM runner_instances WHERE identity_key = 'runner-test'), ?, ?, ?, ?, ?,
                    'tester', 'RUNNING', ?, ?, CURRENT_TIMESTAMP(6), 'UNKNOWN', 0)
                """, project.projectId(), project.targetId(), jobId, "token-" + System.nanoTime(), started.pid(),
                Timestamp.from(started.processStartedAt()), started.hostBootId(), started.processGroupId(), status,
                project.port());
        return jdbc.queryForObject("SELECT MAX(id) FROM service_instances", Long.class);
    }

    /** An open instance whose record carries no process identity at all. */
    private long insertIdentitylessInstance(Project project, long jobId) {
        jdbc.update("""
                INSERT INTO service_instances (project_id, target_id, job_id, runner_id, execution_token,
                    run_as, desired_state, status, port, observed_at, health_status, version)
                VALUES (?, ?, ?, (SELECT id FROM runner_instances WHERE identity_key = 'runner-test'), ?,
                    'tester', 'RUNNING', 'RUNNING', ?, CURRENT_TIMESTAMP(6), 'UNKNOWN', 0)
                """, project.projectId(), project.targetId(), jobId, "token-" + System.nanoTime(), project.port());
        return jdbc.queryForObject("SELECT MAX(id) FROM service_instances", Long.class);
    }

    /** One queued deploy of the fixture project with its deployment row, as the API would freeze it. */
    private long enqueueDeploy(Project project, String label, long startVersionId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("targetId", Long.toString(project.targetId()));
        payload.put("version", label);
        payload.put("artifactPath", "dist/app.bin");
        payload.put("buildScriptVersionId", Long.toString(project.buildVersionId()));
        payload.put("executable", "/bin/sh");
        payload.put("cwdRelativePath", ".");
        payload.put("timeoutSeconds", 60);
        payload.put("argv", List.of("-c", BUILD_BODY));
        payload.put("configVersionId", Long.toString(project.configVersionId()));
        long requester = requesterId();
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, ?, ?, 'DEPLOY', 'QUEUED', ?, ?, ?, ?, SHA2(?, 256), 'trace-switch',
                    CURRENT_TIMESTAMP(6))
                """, project.projectId(), project.targetId(), project.buildVersionId(), startVersionId,
                project.configVersionId(), json.writeValueAsString(payload), requester,
                "project:" + project.projectId(), "switch-" + System.nanoTime(), label);
        long jobId = jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
        jdbc.update("""
                INSERT INTO deployments (project_id, target_id, job_id, config_version_id, operation, status,
                    requested_by, created_at)
                VALUES (?, ?, ?, ?, 'DEPLOY', 'QUEUED', ?, CURRENT_TIMESTAMP(6))
                """, project.projectId(), project.targetId(), jobId, project.configVersionId(), requester);
        return jobId;
    }

    /** Verifies the instance's recorded identity against the live process table, never against a port. */
    private ManagedProcessVerifier.State recordedProcessState(long instanceId) {
        return jdbc.query("""
                SELECT pid, process_started_at, host_boot_id FROM service_instances WHERE id = ?
                """, (rs, rowNum) -> ManagedProcessVerifier.verify(rs.getLong("pid"),
                rs.getTimestamp("process_started_at").toInstant(), rs.getString("host_boot_id")),
                instanceId).get(0);
    }

    private Long activeJobOf(Project project) {
        return jdbc.queryForObject("SELECT active_job_id FROM deployment_targets WHERE id = ?", Long.class,
                project.targetId());
    }

    private static long loggedDowntime(String log) {
        Matcher matcher = DOWNTIME.matcher(log);
        assertThat(matcher.find()).as("a downtime measurement was written to the job log").isTrue();
        return Long.parseLong(matcher.group(1));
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

    /** The requester holds a current MAINTAINER membership with both deploy capabilities, as the API required. */
    private void grantDeployCapabilities(long projectId) {
        jdbc.update("""
                INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'MAINTAINER')
                """, projectId, requesterId());
        for (String capability : List.of("DEPLOY_NONPROD", "DEPLOY_PROD")) {
            jdbc.update("""
                    INSERT INTO project_member_capabilities (member_id, capability)
                    SELECT id, ? FROM project_members WHERE project_id = ? AND user_id = ?
                    """, capability, projectId, requesterId());
        }
    }

    /** A port that was bound and released again, so the fixture's service can bind it for real. */
    private static int reservedFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private record Project(long projectId, long targetId, int port, long buildVersionId, long configVersionId,
                           Path directory) {
    }

    private record InstanceProcess(long pid, Timestamp startedAt, String bootId) {
    }
}
