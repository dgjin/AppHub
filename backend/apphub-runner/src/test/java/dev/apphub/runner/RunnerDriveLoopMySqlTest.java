package dev.apphub.runner;

import dev.apphub.core.execution.HealthProbe;
import dev.apphub.core.execution.JobLeaseService;
import dev.apphub.core.execution.JobLogStore;
import dev.apphub.core.execution.JobRecoveryService;
import dev.apphub.core.release.ArtifactStore;
import dev.apphub.core.release.TargetLeaseService;
import dev.apphub.runner.execution.ProcessRunner;
import dev.apphub.runner.execution.RunnerJobLoop;
import dev.apphub.runner.execution.ServiceLauncher;
import dev.apphub.runner.execution.ServiceSwitchover;
import org.flywaydb.core.Flyway;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The drive loop and heartbeat against real MySQL: a deployed runner claims and executes work continuously
 * until stopped, refreshes its heartbeat independently of the passes, and refuses to start when its
 * identity is not registered. The one-shot lifecycle (drive-loop=false) must stay untouched for the
 * packaged-artifact verification.
 */
@Testcontainers
class RunnerDriveLoopMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_drive_test")
            .withUsername("apphub_drive")
            .withPassword("isolated-drive-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private static final Path PROJECT_BASE = createDirectory("apphub-drive-project");
    private static final Path LOG_DIRECTORY = createDirectory("apphub-drive-logs");
    private static final Path ARTIFACT_DIRECTORY = createDirectory("apphub-drive-artifacts");

    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;

    private static Path createDirectory(String prefix) {
        try {
            Path directory = Files.createTempDirectory(prefix).toRealPath();
            Files.createDirectories(directory.resolve("proj/src"));
            return directory;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare " + prefix, failure);
        }
    }

    @BeforeEach
    void setUp() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword()));
        jdbc.update("DELETE FROM execution_jobs");
        ensureFixtures();
    }

    private void ensureFixtures() {
        if (!jdbc.queryForList("SELECT id FROM project_roots", Long.class).isEmpty()) {
            return;
        }
        jdbc.update("""
                INSERT INTO app_users (username, password_hash, display_name, global_role, created_at)
                VALUES ('requester', 'hash', 'Requester', 'USER', CURRENT_TIMESTAMP(6))
                """);
        long requester = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        jdbc.update("""
                INSERT INTO project_roots (id, name, canonical_path, path_hash, created_by)
                VALUES (1, 'Drive root', ?, SHA2(?, 256), ?)
                """, PROJECT_BASE.toString(), PROJECT_BASE.toString(), requester);
        jdbc.update("""
                INSERT INTO projects (id, root_id, name, relative_path, path_hash)
                VALUES (1, 1, 'Drive project', 'proj', SHA2('proj', 256))
                """);
        jdbc.update("""
                INSERT INTO project_scripts (project_id, name, display_name, enabled, archived, version)
                VALUES (1, 'echo-job', 'Echo job', b'0', b'0', 0)
                """);
        long scriptId = jdbc.queryForObject("SELECT id FROM project_scripts", Long.class);
        jdbc.update("""
                INSERT INTO script_versions (project_id, script_id, version_no, executable, args_template,
                    parameter_schema, cwd_relative_path, kind, sensitive_category, timeout_seconds, manifest_digest,
                    storage_key, created_by, created_at)
                VALUES (1, ?, 1, '/bin/echo', '["drive-ran"]', '{"type":"object","properties":{},"required":[],
                    "additionalProperties":false}', '.', 'COMMAND', 'GENERAL', 60, SHA2('m', 256), 'k', ?,
                    CURRENT_TIMESTAMP(6))
                """, scriptId, requester);
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions", Long.class);
        jdbc.update("""
                UPDATE project_scripts SET current_version_id = ?, enabled = b'1', version = version + 1
                WHERE id = ?
                """, versionId, scriptId);
        // One registered heartbeat row and one deliberately unregistered identity for the fail-closed test.
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('runner-drive', 0, CURRENT_TIMESTAMP(6) - INTERVAL 120 SECOND,
                    CURRENT_TIMESTAMP(6) - INTERVAL 60 SECOND, 'RUNNING')
                """);
    }

    private RunnerProperties properties(String identity, boolean drive) {
        return new RunnerProperties(identity, 30, 4, "/usr/bin:/bin", List.of(), LOG_DIRECTORY.toString(),
                JobLogStore.DEFAULT_MAX_BYTES, ARTIFACT_DIRECTORY.toString(), ArtifactStore.DEFAULT_QUOTA_BYTES,
                drive, 1, 2);
    }

    private RunnerJobLoop loop() {
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var leases = new JobLeaseService(jdbc,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), Duration.ofSeconds(30), 3);
        var logs = new JobLogStore(LOG_DIRECTORY.toString());
        var targetLeases = new TargetLeaseService(jdbc);
        var healthProbe = new HealthProbe();
        return new RunnerJobLoop(jdbc, leases, new JobRecoveryService(jdbc), logs, new ProcessRunner(), json,
                properties("runner-drive", true), new ArtifactStore(ARTIFACT_DIRECTORY.toString()), targetLeases,
                healthProbe, new ServiceSwitchover(jdbc, logs, new ServiceLauncher(), healthProbe, targetLeases,
                json));
    }

    @Test
    void theDriveLoopExecutesQueuedWorkAndTheHeartbeatOutlivesThePass() throws Exception {
        long jobId = enqueueCommand();
        RunnerProperties properties = properties("runner-drive", true);
        RunnerStartup startup = new RunnerStartup(loop(), properties, new RunnerHeartbeat(jdbc, properties));

        try (ExecutorService runner = Executors.newSingleThreadExecutor()) {
            Future<?> driving = runner.submit(() -> startup.run(null));
            awaitStatus(jobId, "SUCCEEDED");
            assertThat(readLog(jobId)).contains("drive-ran");
            // The heartbeat is refreshed by its own schedule, so it keeps moving after the pass is done.
            var firstBeat = heartbeatAt();
            Thread.sleep(2_500);
            assertThat(heartbeatAt()).isAfter(firstBeat);
            assertThat(jdbc.queryForObject("SELECT status FROM runner_instances WHERE identity_key = 'runner-drive'",
                    String.class)).isEqualTo("RUNNING");

            startup.stop();
            driving.get(10, TimeUnit.SECONDS);
        }
        // A graceful stop records the runner as stopped instead of leaving a dead-looking heartbeat.
        assertThat(jdbc.queryForObject("SELECT status FROM runner_instances WHERE identity_key = 'runner-drive'",
                String.class)).isEqualTo("STOPPED");
    }

    @Test
    void anUnregisteredIdentityRefusesToStartAndClaimsNothing() {
        long jobId = enqueueCommand();
        RunnerProperties properties = properties("runner-unregistered", true);
        RunnerStartup startup = new RunnerStartup(loop(), properties, new RunnerHeartbeat(jdbc, properties));

        assertThatThrownBy(() -> startup.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("runner-unregistered")
                .hasMessageContaining("not registered");
        assertThat(jdbc.queryForMap("SELECT status, lease_owner FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "QUEUED").containsEntry("lease_owner", null);
    }

    @Test
    void theOneShotLifecycleReconcilesWithoutHeartbeatOrClaiming() {
        long jobId = enqueueCommand();
        var beatBefore = heartbeatAt();
        // The row must come out of the one-shot exactly as it went in: a graceful stop from another test
        // in this class writes STOPPED, and the reconcile-only lifecycle must touch neither the heartbeat
        // nor the status - the packaged-artifact verification depends on that.
        String statusBefore = runnerStatus();
        RunnerProperties properties = properties("runner-drive", false);
        RunnerStartup startup = new RunnerStartup(loop(), properties, new RunnerHeartbeat(jdbc, properties));

        // Returns immediately: reconcile, log, exit - the lifecycle the packaged verification expects.
        startup.run(null);

        assertThat(heartbeatAt()).isEqualTo(beatBefore);
        assertThat(jdbc.queryForMap("SELECT status, lease_owner FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "QUEUED").containsEntry("lease_owner", null);
        assertThat(runnerStatus()).isEqualTo(statusBefore);
    }

    private String runnerStatus() {
        return jdbc.queryForObject("SELECT status FROM runner_instances WHERE identity_key = 'runner-drive'",
                String.class);
    }

    private Timestamp heartbeatAt() {
        return jdbc.queryForObject("SELECT heartbeat_at FROM runner_instances WHERE identity_key = 'runner-drive'",
                Timestamp.class);
    }

    private void awaitStatus(long jobId, String status) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            String current = jdbc.queryForObject("SELECT status FROM execution_jobs WHERE id = ?", String.class, jobId);
            if (status.equals(current)) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Job " + jobId + " never reached " + status);
    }

    private String readLog(long jobId) {
        try {
            return Files.readString(LOG_DIRECTORY.resolve(jobId + ".log"));
        } catch (IOException unreadable) {
            throw new IllegalStateException("No log for job " + jobId, unreadable);
        }
    }

    private long enqueueCommand() {
        String payload = json.writeValueAsString(Map.of("executable", "/bin/echo", "argv", List.of("drive-ran"),
                "cwdRelativePath", ".", "timeoutSeconds", 60, "versionNo", 1));
        long scriptId = jdbc.queryForObject("SELECT id FROM project_scripts", Long.class);
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions", Long.class);
        long requester = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, script_id, script_version_id, type, status, payload,
                    requested_by, idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (1, 1, ?, ?, 'COMMAND', 'QUEUED', ?, ?, 'project:1', ?, SHA2(?, 256), 'trace-drive',
                    CURRENT_TIMESTAMP(6))
                """, scriptId, versionId, payload, requester, "drive-" + System.nanoTime(), "drive");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }
}
