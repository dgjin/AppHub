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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The requester's authorization is re-read when a deployment or rollback is claimed and once more before a
 * running instance is stopped. A capability or membership withdrawn after enqueue - or a disabled account -
 * refuses the job before anything is built or stopped: no release, instance or pointer moves, and the target
 * lease is released. A production target needs DEPLOY_PROD specifically, a revocation that was undone lets
 * the work run for real, and a withdrawal during a long build refuses the switch with the old instance
 * untouched while the artifact that was already produced stays retained.
 */
@Testcontainers
class RunnerAuthorizationRecheckMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_auth_recheck_test")
            .withUsername("apphub_auth_recheck")
            .withPassword("isolated-auth-recheck-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private static final Path PROJECT_BASE = createDirectory("apphub-auth-recheck-base");
    private static final Path LOG_DIRECTORY = createDirectory("apphub-auth-recheck-logs");
    private static final Path ARTIFACT_DIRECTORY = createDirectory("apphub-auth-recheck-artifacts");
    private static final Path HEALTH_SERVER_SOURCE = TestHealthServer.writeSource(PROJECT_BASE);
    private static final String BUILD_BODY = "mkdir -p dist && printf built-auth > dist/app.bin";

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
    void aRevokedCapabilityRefusesTheQueuedDeployBeforeAnythingRuns() throws Exception {
        Project project = newProject("revoked", 15);
        long jobId = enqueueDeploy(project, "v1.0.0", healthServerVersion(project, "start-shared"));

        revokeDeployCapabilities(project.projectId());
        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.failed()).containsExactly(jobId);
        assertThat(terminalJob(jobId)).containsEntry("status", "FAILED")
                .containsEntry("error_code", "AUTHORIZATION_REVOKED");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "AUTHORIZATION_REVOKED");
        // The refusal is the first thing that happens: no build, no artifact, no release, no instance row.
        assertThat(readLog(jobId)).contains("refused before spawn: AUTHORIZATION_REVOKED").doesNotContain("# build ");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                project.targetId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_instances WHERE target_id = ?", Integer.class,
                project.targetId())).isZero();
        assertThat(activeReleaseOf(project)).isNull();
        // A refusal is a terminal write-back, so the target lease is released again.
        assertThat(activeJobOf(project)).isNull();
    }

    @Test
    void aDowngradedMembershipRefusesTheQueuedDeploy() throws Exception {
        Project project = newProject("downgraded", 15);
        long jobId = enqueueDeploy(project, "v1.0.0", healthServerVersion(project, "start-shared"));

        // The role drops to VIEWER while the capability rows are still there: the role alone refuses it.
        jdbc.update("""
                UPDATE project_members SET project_role = 'VIEWER' WHERE project_id = ? AND user_id = ?
                """, project.projectId(), requesterId());
        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.failed()).containsExactly(jobId);
        assertThat(terminalJob(jobId)).containsEntry("status", "FAILED")
                .containsEntry("error_code", "AUTHORIZATION_REVOKED");
        assertThat(readLog(jobId)).contains("refused before spawn: AUTHORIZATION_REVOKED").doesNotContain("# build ");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                project.targetId())).isZero();
        assertThat(activeReleaseOf(project)).isNull();
        assertThat(activeJobOf(project)).isNull();
    }

    @Test
    void aDisabledAccountRefusesTheDeployAndAReEnabledOneRunsItForReal() throws Exception {
        Project project = newProject("disabled", 15);
        long start = healthServerVersion(project, "start-shared");
        long refused = enqueueDeploy(project, "v1.0.0", start);

        jdbc.update("UPDATE app_users SET enabled = b'0' WHERE id = ?", requesterId());
        assertThat(loop.runOnce().failed()).containsExactly(refused);
        assertThat(terminalJob(refused)).containsEntry("error_code", "AUTHORIZATION_REVOKED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_instances WHERE target_id = ?", Integer.class,
                project.targetId())).isZero();

        // The revocation is undone: the same target, requester and script now deploy for real.
        jdbc.update("UPDATE app_users SET enabled = b'1' WHERE id = ?", requesterId());
        long accepted = enqueueDeploy(project, "v1.1.0", start);
        assertThat(loop.runOnce().succeeded()).containsExactly(accepted);
        long release = releaseId(project, "v1.1.0");
        assertThat(activeReleaseOf(project)).isEqualTo(release);
        assertThat(instanceStatus(project)).isEqualTo("RUNNING");
        assertThat(instanceHealth(project)).isEqualTo("UP");
        assertThat(activeJobOf(project)).isNull();
    }

    @Test
    void aProductionTargetNeedsTheProductionCapabilitySpecifically() throws Exception {
        Project project = newProject("production", 15);
        jdbc.update("UPDATE deployment_targets SET environment = 'PRODUCTION' WHERE id = ?", project.targetId());
        long start = healthServerVersion(project, "start-shared");
        revokeDeployCapabilities(project.projectId());
        grantCapability(project.projectId(), "DEPLOY_NONPROD");

        long refused = enqueueDeploy(project, "v1.0.0", start);
        assertThat(loop.runOnce().failed()).containsExactly(refused);
        assertThat(terminalJob(refused)).containsEntry("error_code", "AUTHORIZATION_REVOKED");
        assertThat(readLog(refused)).contains("refused before spawn: AUTHORIZATION_REVOKED");
        assertThat(activeReleaseOf(project)).isNull();

        // The environment-specific capability is what was missing: granting it makes the same target deployable.
        grantCapability(project.projectId(), "DEPLOY_PROD");
        long accepted = enqueueDeploy(project, "v1.1.0", start);
        assertThat(loop.runOnce().succeeded()).containsExactly(accepted);
        assertThat(activeReleaseOf(project)).isEqualTo(releaseId(project, "v1.1.0"));
        assertThat(instanceHealth(project)).isEqualTo("UP");
    }

    @Test
    void aRevokedCapabilityRefusesTheRollbackWithTheRunningInstanceUntouched() throws Exception {
        Project project = newProject("rollback-revoked", 15);
        long sharedStart = healthServerVersion(project, "start-shared");
        long first = enqueueDeploy(project, "v1.0.0", sharedStart);
        assertThat(loop.runOnce().succeeded()).containsExactly(first);
        long second = enqueueDeploy(project, "v2.0.0", sharedStart);
        assertThat(loop.runOnce().succeeded()).containsExactly(second);
        long liveRelease = releaseId(project, "v2.0.0");
        long liveInstance = instanceId(project);

        long rollback = enqueueRollback(project, releaseId(project, "v1.0.0"));
        revokeDeployCapabilities(project.projectId());
        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.failed()).containsExactly(rollback);
        assertThat(terminalJob(rollback)).containsEntry("error_code", "AUTHORIZATION_REVOKED");
        assertThat(readLog(rollback)).contains("refused before stopping anything: AUTHORIZATION_REVOKED")
                .doesNotContain("# rolling back to release");
        // The live instance of the active release was never stopped and the pointer never moved.
        assertThat(instanceStatus(project)).isEqualTo("RUNNING");
        assertThat(recordedProcessState(liveInstance)).isEqualTo(ManagedProcessVerifier.State.ALIVE);
        assertThat(activeReleaseOf(project)).isEqualTo(liveRelease);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                project.targetId())).isEqualTo(2);
        assertThat(activeJobOf(project)).isNull();

        // The revocation is undone: a fresh rollback restores the old release through the real switchover.
        grantCapability(project.projectId(), "DEPLOY_NONPROD");
        long retried = enqueueRollback(project, releaseId(project, "v1.0.0"));
        assertThat(loop.runOnce().succeeded()).containsExactly(retried);
        assertThat(activeReleaseOf(project)).isEqualTo(releaseId(project, "v1.0.0"));
        assertThat(instanceStatus(project)).isEqualTo("RUNNING");
        assertThat(instanceHealth(project)).isEqualTo("UP");
        assertThat(readLog(retried)).contains("rollback re-uses retained release v1.0.0; no build");
    }

    @Test
    void aCapabilityWithdrawnDuringTheBuildRefusesTheSwitchWithTheOldInstanceUntouched() throws Exception {
        Project project = newProject("mid-build", 15);
        long sharedStart = healthServerVersion(project, "start-shared");
        long deployed = enqueueDeploy(project, "v1.0.0", sharedStart);
        assertThat(loop.runOnce().succeeded()).containsExactly(deployed);
        long liveRelease = releaseId(project, "v1.0.0");
        long liveInstance = instanceId(project);

        // The second build is slow enough for the revocation to land while it runs.
        long jobId = enqueueDeploy(project, "v2.0.0", sharedStart,
                "mkdir -p dist && sleep 3 && printf built-slow > dist/app.bin");
        RunnerJobLoop.PassReport report;
        try (ExecutorService passes = Executors.newSingleThreadExecutor()) {
            Future<RunnerJobLoop.PassReport> running = passes.submit(() -> loop.runOnce());
            awaitDeploymentStatus(jobId, "BUILDING");
            revokeDeployCapabilities(project.projectId());
            report = running.get(60, TimeUnit.SECONDS);
        }

        assertThat(report.failed()).containsExactly(jobId);
        assertThat(terminalJob(jobId)).containsEntry("error_code", "AUTHORIZATION_REVOKED");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "AUTHORIZATION_REVOKED");
        String log = readLog(jobId);
        assertThat(log).contains("# build ").contains("refused before stopping the running instance: "
                + "AUTHORIZATION_REVOKED").doesNotContain("# switching to release");
        // The running instance was never stopped and the pointer never moved.
        assertThat(instanceStatus(project)).isEqualTo("RUNNING");
        assertThat(recordedProcessState(liveInstance)).isEqualTo(ManagedProcessVerifier.State.ALIVE);
        assertThat(activeReleaseOf(project)).isEqualTo(liveRelease);
        assertThat(activeJobOf(project)).isNull();
        // The build itself already happened before the withdrawal: its verified release stays retained.
        assertThat(jdbc.queryForObject("SELECT verified FROM releases WHERE target_id = ? AND version_label = ?",
                Boolean.class, project.targetId(), "v2.0.0")).isTrue();
    }

    /** Waits until the pass has committed the deployment state, so a revocation lands while it runs. */
    private void awaitDeploymentStatus(long jobId, String status) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            String current = jdbc.queryForObject("SELECT status FROM deployments WHERE job_id = ?", String.class,
                    jobId);
            if (status.equals(current)) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Deployment of job " + jobId + " never reached " + status);
    }

    private Map<String, Object> terminalJob(long jobId) {
        return jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId);
    }

    private Long activeReleaseOf(Project project) {
        return jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?", Long.class,
                project.targetId());
    }

    private Long activeJobOf(Project project) {
        return jdbc.queryForObject("SELECT active_job_id FROM deployment_targets WHERE id = ?", Long.class,
                project.targetId());
    }

    private long instanceId(Project project) {
        return jdbc.queryForObject("""
                SELECT id FROM service_instances WHERE target_id = ? AND status = 'RUNNING' ORDER BY id DESC LIMIT 1
                """, Long.class, project.targetId());
    }

    private String instanceStatus(Project project) {
        return jdbc.queryForObject("""
                SELECT status FROM service_instances WHERE target_id = ? ORDER BY id DESC LIMIT 1
                """, String.class, project.targetId());
    }

    private String instanceHealth(Project project) {
        return jdbc.queryForObject("""
                SELECT health_status FROM service_instances WHERE target_id = ? ORDER BY id DESC LIMIT 1
                """, String.class, project.targetId());
    }

    /** Verifies the instance's recorded identity against the live process table, never against a port. */
    private ManagedProcessVerifier.State recordedProcessState(long instanceId) {
        return jdbc.query("""
                SELECT pid, process_started_at, host_boot_id FROM service_instances WHERE id = ?
                """, (rs, rowNum) -> ManagedProcessVerifier.verify(rs.getLong("pid"),
                rs.getTimestamp("process_started_at").toInstant(), rs.getString("host_boot_id")),
                instanceId).get(0);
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
                VALUES (1, 'Auth recheck root', ?, SHA2(?, 256), ?)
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
                """, "Auth " + tag, relativePath, relativePath);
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

    private long enqueueDeploy(Project project, String label, long startVersionId) throws Exception {
        return enqueueDeploy(project, label, startVersionId, BUILD_BODY);
    }

    /** One queued deploy of the fixture project with its deployment row, as the API would freeze it. */
    private long enqueueDeploy(Project project, String label, long startVersionId, String buildBody) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("targetId", Long.toString(project.targetId()));
        payload.put("version", label);
        payload.put("artifactPath", "dist/app.bin");
        payload.put("buildScriptVersionId", Long.toString(project.buildVersionId()));
        payload.put("executable", "/bin/sh");
        payload.put("cwdRelativePath", ".");
        payload.put("timeoutSeconds", 60);
        payload.put("argv", List.of("-c", buildBody));
        payload.put("configVersionId", Long.toString(project.configVersionId()));
        long requester = requesterId();
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, ?, ?, 'DEPLOY', 'QUEUED', ?, ?, ?, ?, SHA2(?, 256), 'trace-auth-recheck',
                    CURRENT_TIMESTAMP(6))
                """, project.projectId(), project.targetId(), project.buildVersionId(), startVersionId,
                project.configVersionId(), json.writeValueAsString(payload), requester,
                "project:" + project.projectId(), "deploy-" + System.nanoTime(), label);
        long jobId = jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
        jdbc.update("""
                INSERT INTO deployments (project_id, target_id, job_id, config_version_id, operation, status,
                    requested_by, created_at)
                VALUES (?, ?, ?, ?, 'DEPLOY', 'QUEUED', ?, CURRENT_TIMESTAMP(6))
                """, project.projectId(), project.targetId(), jobId, project.configVersionId(), requester);
        return jobId;
    }

    /**
     * One queued rollback with its deployment row, frozen exactly as the API freezes it: the job carries
     * only the release id, and the release's own pinned versions are copied onto the job columns.
     */
    private long enqueueRollback(Project project, long releaseId) throws Exception {
        Map<String, Object> release = jdbc.queryForMap("""
                SELECT version_label, build_script_version_id, start_script_version_id, config_version_id
                FROM releases WHERE id = ?
                """, releaseId);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("targetId", Long.toString(project.targetId()));
        payload.put("releaseId", Long.toString(releaseId));
        payload.put("version", release.get("version_label"));
        long requester = requesterId();
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, ?, ?, 'ROLLBACK', 'QUEUED', ?, ?, ?, ?, SHA2(?, 256), 'trace-auth-recheck',
                    CURRENT_TIMESTAMP(6))
                """, project.projectId(), project.targetId(),
                ((Number) release.get("build_script_version_id")).longValue(),
                ((Number) release.get("start_script_version_id")).longValue(),
                ((Number) release.get("config_version_id")).longValue(), json.writeValueAsString(payload), requester,
                "project:" + project.projectId(), "rollback-" + System.nanoTime(), "rollback-" + releaseId);
        long jobId = jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
        jdbc.update("""
                INSERT INTO deployments (project_id, target_id, job_id, config_version_id, operation, status,
                    requested_by, created_at)
                VALUES (?, ?, ?, ?, 'ROLLBACK', 'QUEUED', ?, CURRENT_TIMESTAMP(6))
                """, project.projectId(), project.targetId(), jobId,
                ((Number) release.get("config_version_id")).longValue(), requester);
        return jobId;
    }

    private long releaseId(Project project, String label) {
        return jdbc.queryForObject("SELECT id FROM releases WHERE target_id = ? AND version_label = ?", Long.class,
                project.targetId(), label);
    }

    /** The requester holds a current MAINTAINER membership with both deploy capabilities, as the API required. */
    private void grantDeployCapabilities(long projectId) {
        jdbc.update("""
                INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'MAINTAINER')
                """, projectId, requesterId());
        grantCapability(projectId, "DEPLOY_NONPROD");
        grantCapability(projectId, "DEPLOY_PROD");
    }

    private void grantCapability(long projectId, String capability) {
        jdbc.update("""
                INSERT INTO project_member_capabilities (member_id, capability)
                SELECT id, ? FROM project_members WHERE project_id = ? AND user_id = ?
                """, capability, projectId, requesterId());
    }

    private void revokeDeployCapabilities(long projectId) {
        jdbc.update("""
                DELETE FROM project_member_capabilities
                WHERE member_id = (SELECT id FROM project_members WHERE project_id = ? AND user_id = ?)
                """, projectId, requesterId());
    }

    private long requesterId() {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
    }

    private String readLog(long jobId) {
        try {
            return Files.readString(LOG_DIRECTORY.resolve(jobId + ".log"));
        } catch (IOException unreadable) {
            throw new IllegalStateException("No log for job " + jobId, unreadable);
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
