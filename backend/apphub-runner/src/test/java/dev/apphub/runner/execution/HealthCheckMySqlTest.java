package dev.apphub.runner.execution;

import com.sun.net.httpserver.HttpServer;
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
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The health check stage against real MySQL, a real child process and a real socket: only a verified live
 * process that answers its registered path becomes UP. A process that is gone or no longer matches its
 * recorded identity is DOWN whatever occupies the port, a probe failure is recorded as measured, and a
 * check that cannot observe anything writes no health at all.
 */
@Testcontainers
class HealthCheckMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_health_test")
            .withUsername("apphub_health")
            .withPassword("isolated-health-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private static final Path PROJECT_BASE = createDirectory("apphub-health-project");
    private static final Path LOG_DIRECTORY = createDirectory("apphub-health-logs");
    private static final Path ARTIFACT_DIRECTORY = createDirectory("apphub-health-artifacts");

    private final ObjectMapper json = new ObjectMapper();
    private final List<HttpServer> servers = new ArrayList<>();
    private final List<Process> children = new ArrayList<>();
    private final AtomicInteger probeRequests = new AtomicInteger();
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
        probeRequests.set(0);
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
    void stopServersAndChildren() {
        servers.forEach(server -> server.stop(0));
        servers.clear();
        children.forEach(Process::destroyForcibly);
        children.clear();
    }

    @Test
    void anAliveProcessAnsweringItsRegisteredPathBecomesUp() throws Exception {
        int port = answeringServer(200);
        Fixture fixture = newFixture("up", port, "/health", 2);
        long instanceId = runningInstance(fixture, startChild());
        long jobId = enqueueHealthCheck(fixture, frozenProbePayload(fixture, port, "/health", 2));

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        Map<String, Object> instance = jdbc.queryForMap("""
                SELECT health_status, health_error_code, health_latency_ms, health_checked_at, observed_at, status,
                    version FROM service_instances WHERE id = ?
                """, instanceId);
        assertThat(instance).containsEntry("health_status", "UP").containsEntry("health_error_code", null)
                .containsEntry("status", "RUNNING").containsEntry("version", 1L);
        assertThat((Long) instance.get("health_latency_ms")).isNotNull().isGreaterThanOrEqualTo(0L);
        assertThat(instance.get("health_checked_at")).isNotNull();
        assertThat(instance.get("observed_at")).isNotNull();
        assertThat(jdbc.queryForMap("SELECT status, error_code, lease_owner FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "SUCCEEDED").containsEntry("error_code", null)
                .containsEntry("lease_owner", null);
        assertThat(readLog(jobId)).contains("instance " + instanceId + " probed UP");
    }

    @Test
    void aPortOccupiedBySomeoneElseNeverTurnsAStoppedProcessHealthy() throws Exception {
        // Something else answers 200 on the registered port; only the recorded process may ever make it UP.
        int port = answeringServer(200);
        Fixture fixture = newFixture("occupied", port, "/health", 2);
        Process gone = new ProcessBuilder("/bin/sh", "-c", "exit 0").start();
        long pid = gone.pid();
        Instant recorded = gone.info().startInstant().orElseThrow();
        gone.waitFor();
        long jobId = enqueueHealthCheck(fixture, frozenProbePayload(fixture, port, "/health", 2));
        long instanceJob = instanceJob(fixture);
        long instanceId = insertInstance(fixture, instanceJob, pid, recorded, "RUNNING");

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("""
                SELECT health_status, health_error_code, health_latency_ms, status FROM service_instances WHERE id = ?
                """, instanceId)).containsEntry("health_status", "DOWN")
                .containsEntry("health_error_code", "PROCESS_EXITED").containsEntry("health_latency_ms", null)
                .containsEntry("status", "FAILED");
        assertThat(readLog(jobId)).contains("PROCESS_EXITED");
        // The occupied port was never even probed: the recorded process is the only admissible subject.
        assertThat(probeRequests).hasValue(0);
    }

    @Test
    void anAliveProcessWithNothingListeningIsDownWithoutBeingMarkedFailed() throws Exception {
        int port = reservedFreePort();
        Fixture fixture = newFixture("refused", port, "/health", 2);
        long instanceId = runningInstance(fixture, startChild());
        long jobId = enqueueHealthCheck(fixture, frozenProbePayload(fixture, port, "/health", 2));

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        // The probe measured a real refusal: the process runs, but a service answering nothing must never be
        // observed as running, so the lifecycle state stays where it was and the instance is not failed either.
        assertThat(jdbc.queryForMap("""
                SELECT health_status, health_error_code, status FROM service_instances WHERE id = ?
                """, instanceId)).containsEntry("health_status", "DOWN")
                .containsEntry("health_error_code", "CONNECTION_REFUSED").containsEntry("status", "STARTING");
        assertThat(readLog(jobId)).contains("CONNECTION_REFUSED");
    }

    @Test
    void aTargetWithoutAnOpenInstanceFailsWithoutWritingHealth() throws Exception {
        int port = answeringServer(200);
        Fixture fixture = newFixture("stopped", port, "/health", 2);
        long instanceJob = instanceJob(fixture);
        long stopped = insertInstance(fixture, instanceJob, null, null, "STOPPED");
        long jobId = enqueueHealthCheck(fixture, frozenProbePayload(fixture, port, "/health", 2));

        assertThat(loop.runOnce().failed()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "HEALTH_NO_INSTANCE");
        // The stopped instance row is exactly as it was: no health was invented for it.
        assertThat(jdbc.queryForMap("""
                SELECT health_status, health_checked_at, status, version FROM service_instances WHERE id = ?
                """, stopped)).containsEntry("health_status", "UNKNOWN").containsEntry("health_checked_at", null)
                .containsEntry("status", "STOPPED").containsEntry("version", 0L);
        assertThat(readLog(jobId)).contains("refused before probing: HEALTH_NO_INSTANCE");
    }

    @Test
    void anInstanceWithoutRecordedProcessIdentityIsDownAndNeverProbed() throws Exception {
        int port = answeringServer(200);
        Fixture fixture = newFixture("identityless", port, "/health", 2);
        long instanceJob = instanceJob(fixture);
        long instanceId = insertInstance(fixture, instanceJob, null, null, "STARTING");
        long jobId = enqueueHealthCheck(fixture, frozenProbePayload(fixture, port, "/health", 2));

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("""
                SELECT health_status, health_error_code, status FROM service_instances WHERE id = ?
                """, instanceId)).containsEntry("health_status", "DOWN")
                .containsEntry("health_error_code", "PROCESS_EXITED").containsEntry("status", "FAILED");
        // No process identity exists, so nothing was contacted: a healthy port alone is not an observation.
        assertThat(probeRequests).hasValue(0);
    }

    @Test
    void aReusedPidWithADifferentStartInstantIsNeverProbedAsHealthy() throws Exception {
        int port = answeringServer(200);
        Fixture fixture = newFixture("reused", port, "/health", 2);
        Process child = startChild();
        Instant earlierBoot = child.info().startInstant().orElseThrow().minusSeconds(3600);
        long instanceId = runningInstance(fixture, child, earlierBoot);
        long jobId = enqueueHealthCheck(fixture, frozenProbePayload(fixture, port, "/health", 2));

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("""
                SELECT health_status, health_error_code, status FROM service_instances WHERE id = ?
                """, instanceId)).containsEntry("health_status", "DOWN")
                .containsEntry("health_error_code", "PROCESS_IDENTITY_MISMATCH").containsEntry("status", "FAILED");
        // A process answering to the same PID but a different start instant is not this instance.
        assertThat(probeRequests).hasValue(0);
    }

    @Test
    void aFrozenPayloadThatCannotDescribeAProbeIsRefusedBeforeAnythingIsTouched() throws Exception {
        Fixture fixture = newFixture("invalid", 8080, "/health", 2);
        long jobId = enqueueHealthCheck(fixture, "{\"port\":0,\"healthPath\":\"health\",\"healthTimeoutSeconds\":0}");

        assertThat(loop.runOnce().failed()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "HEALTH_CHECK_PAYLOAD_INVALID");
        assertThat(readLog(jobId)).contains("refused before probing: HEALTH_CHECK_PAYLOAD_INVALID");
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
                VALUES (1, 'Health root', ?, SHA2(?, 256), ?)
                """, PROJECT_BASE.toString(), PROJECT_BASE.toString(), requesterId());
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('runner-test', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                """);
    }

    /** One isolated project with its approved versions and a target that declares the registered probe. */
    private Fixture newFixture(String tag, int port, String healthPath, int healthTimeoutSeconds) {
        String relativePath = "proj-" + tag;
        try {
            Files.createDirectories(PROJECT_BASE.resolve(relativePath));
        } catch (IOException unreadable) {
            throw new IllegalStateException("Unable to create the project directory", unreadable);
        }
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (1, ?, ?, SHA2(?, 256))
                """, "Health " + tag, relativePath, relativePath);
        long projectId = jdbc.queryForObject("SELECT id FROM projects WHERE relative_path = ?", Long.class,
                relativePath);
        long buildVersionId = insertScriptVersion(projectId, "build-" + tag, "/bin/sh", "COMMAND");
        long startVersionId = insertScriptVersion(projectId, "start-" + tag, "/bin/sleep", "SERVICE");
        long configVersionId = insertConfigVersion(projectId);
        jdbc.update("""
                INSERT INTO deployment_targets (project_id, environment, driver, build_script_version_id,
                    start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, version)
                VALUES (?, 'DEVELOPMENT', 'LOCAL_PROCESS', ?, ?, 'dist/app.bin', ?, ?, ?, 0)
                """, projectId, buildVersionId, startVersionId, port, healthPath, healthTimeoutSeconds);
        long targetId = jdbc.queryForObject("SELECT id FROM deployment_targets WHERE project_id = ?", Long.class,
                projectId);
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
                VALUES (?, 1, ?, ?, ?, ?, 'DEPLOY', 'SUCCEEDED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-health',
                    CURRENT_TIMESTAMP(6))
                """, fixture.projectId(), fixture.targetId(), fixture.buildVersionId(), fixture.startVersionId(),
                fixture.configVersionId(), requesterId(), "project:" + fixture.projectId(),
                "deploy-" + System.nanoTime(), "instance-job");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private long runningInstance(Fixture fixture, Process child) {
        return runningInstance(fixture, child, child.info().startInstant().orElseThrow());
    }

    /** An instance whose recorded process identity matches the live child, opened in the given state. */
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

    /** One queued health check whose payload freezes the registered probe configuration. */
    private long enqueueHealthCheck(Fixture fixture, String payload) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, 'HEALTH_CHECK', 'QUEUED', ?, ?, ?, ?, SHA2(?, 256), 'trace-health',
                    CURRENT_TIMESTAMP(6))
                """, fixture.projectId(), fixture.targetId(), payload, requesterId(),
                "project:" + fixture.projectId(), "health-" + System.nanoTime(), "health");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private String frozenProbePayload(Fixture fixture, int port, String healthPath, int timeoutSeconds) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("targetId", Long.toString(fixture.targetId()));
        payload.put("port", port);
        payload.put("healthPath", healthPath);
        payload.put("healthTimeoutSeconds", timeoutSeconds);
        return json.writeValueAsString(payload);
    }

    private Process startChild() throws IOException {
        Process child = new ProcessBuilder("/bin/sleep", "30").start();
        children.add(child);
        return child;
    }

    /** Binds an ephemeral loopback port that answers every request with the given status. */
    private int answeringServer(int status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Daemon threads: a server still serving must never keep the test JVM alive.
        server.setExecutor(Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "health-test-server");
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/", exchange -> {
            probeRequests.incrementAndGet();
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream response = exchange.getResponseBody()) {
                response.write(body);
            }
        });
        server.start();
        servers.add(server);
        return server.getAddress().getPort();
    }

    /** A port that was bound and released again, so nothing listens on it while the probe runs. */
    private static int reservedFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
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
