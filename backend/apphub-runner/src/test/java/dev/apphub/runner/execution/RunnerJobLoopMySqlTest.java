package dev.apphub.runner.execution;

import dev.apphub.core.execution.HealthProbe;
import dev.apphub.core.execution.JobLeaseService;
import dev.apphub.core.execution.JobLogStore;
import dev.apphub.core.execution.JobRecoveryService;
import dev.apphub.core.release.ArtifactStore;
import dev.apphub.core.release.TargetLeaseService;
import dev.apphub.runner.RunnerProperties;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The whole runner pass against real MySQL: claim, execute the frozen payload, log, and write back. */
@Testcontainers
class RunnerJobLoopMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_loop_test")
            .withUsername("apphub_loop")
            .withPassword("isolated-loop-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    /** One container and one project tree are shared, because immutable version rows cannot be recreated. */
    private static final Path PROJECT_BASE = createDirectory("apphub-loop-project");
    private static final Path LOG_DIRECTORY = createDirectory("apphub-loop-logs");
    private static final Path ARTIFACT_DIRECTORY = createDirectory("apphub-loop-artifacts");

    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private DataSource dataSource;
    private RunnerJobLoop loop;
    private JobLeaseService leases;
    private final long projectId = 1L;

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
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        // Only mutable work rows are cleared; version and identity fixtures are created once.
        jdbc.update("DELETE FROM execution_jobs");
        ensureFixtures();
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        leases = new JobLeaseService(jdbc, transactions, Duration.ofSeconds(30), 3);
        loop = loopWith(new ProcessRunner());
    }

    /** A loop whose process boundary is supplied, so unconfirmable stops can be exercised deterministically. */
    private RunnerJobLoop loopWith(ProcessLauncher launcher) {
        return loopWith(launcher, leases, jdbc);
    }

    /** A loop over the given connection boundary, so a mid-run database outage can be injected. */
    private RunnerJobLoop loopWith(ProcessLauncher launcher, JobLeaseService leaseService, JdbcTemplate connection) {
        var logs = new JobLogStore(LOG_DIRECTORY.toString());
        var targetLeases = new TargetLeaseService(connection);
        var healthProbe = new HealthProbe();
        return new RunnerJobLoop(connection, leaseService, new JobRecoveryService(connection), logs, launcher, json,
                new RunnerProperties("runner-test", 30, 4, "/usr/bin:/bin", List.of(), LOG_DIRECTORY.toString(),
                        JobLogStore.DEFAULT_MAX_BYTES, ARTIFACT_DIRECTORY.toString(), ArtifactStore.DEFAULT_QUOTA_BYTES,
                        false, 5, 10),
                new ArtifactStore(ARTIFACT_DIRECTORY.toString()), targetLeases, healthProbe,
                new ServiceSwitchover(connection, logs, new ServiceLauncher(), healthProbe, targetLeases, json));
    }

    private void ensureFixtures() {
        if (!jdbc.queryForList("SELECT id FROM project_roots", Long.class).isEmpty()) {
            return;
        }
        jdbc.update("""
                INSERT INTO app_users (username, password_hash, display_name, global_role, created_at)
                VALUES ('requester', 'hash', 'Requester', 'USER', CURRENT_TIMESTAMP(6))
                """);
        // Scanning is an ADMIN action, so a withdrawn ADMIN account can be exercised against a queued scan.
        jdbc.update("""
                INSERT INTO app_users (username, password_hash, display_name, global_role, created_at)
                VALUES ('scan-admin', 'hash', 'Scan admin', 'ADMIN', CURRENT_TIMESTAMP(6))
                """);
        long requester = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        jdbc.update("""
                INSERT INTO project_roots (id, name, canonical_path, path_hash, created_by)
                VALUES (1, 'Loop root', ?, SHA2(?, 256), ?)
                """, PROJECT_BASE.toString(), PROJECT_BASE.toString(), requester);
        jdbc.update("""
                INSERT INTO projects (id, root_id, name, relative_path, path_hash)
                VALUES (1, 1, 'Loop project', 'proj', SHA2('proj', 256))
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
                VALUES (1, ?, 1, '/bin/echo', '["hello"]', '{"type":"object","properties":{},"required":[],
                    "additionalProperties":false}', '.', 'COMMAND', 'GENERAL', 60, SHA2('m', 256), 'k', ?,
                    CURRENT_TIMESTAMP(6))
                """, scriptId, requester);
        // Pin the head and enable the script, so an approval exists that a test can later withdraw.
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions", Long.class);
        jdbc.update("""
                UPDATE project_scripts SET current_version_id = ?, enabled = b'1', version = version + 1
                WHERE id = ?
                """, versionId, scriptId);
        for (String identity : List.of("runner-test", "runner-lost")) {
            jdbc.update("""
                    INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                    VALUES (?, 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                    """, identity);
        }
    }

    @Test
    void aCommandJobRunsLogsAndReportsItsExitCode() {
        long jobId = enqueueCommand("/bin/echo", List.of("hello", "world"), 30);

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.claimed()).isEqualTo(1);
        assertThat(report.succeeded()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("""
                SELECT status, exit_code, lease_owner, lease_until, started_at, finished_at
                FROM execution_jobs WHERE id = ?
                """, jobId)).containsEntry("status", "SUCCEEDED").containsEntry("exit_code", 0)
                .containsEntry("lease_owner", null).containsEntry("lease_until", null);
        String log = readLog(jobId);
        assertThat(log).contains("claimed by runner-test", "# exec /bin/echo hello world", "hello world");
    }

    @Test
    void shellMetacharactersInsideAnArgumentAreNeverSplitOrInterpreted() {
        long jobId = enqueueCommand("/bin/echo", List.of("a;b", "$HOME", "&& rm -rf /"), 30);

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);
        assertThat(readLog(jobId)).contains("a;b $HOME && rm -rf /");
    }

    @Test
    void aNonZeroExitIsRecordedAsFailedWithTheCode() {
        long jobId = enqueueCommand("/usr/bin/false", List.of(), 30);

        assertThat(loop.runOnce().failed()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, exit_code, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("exit_code", 1)
                .containsEntry("error_code", "NONZERO_EXIT");
    }

    @Test
    void aTimedOutProcessIsConfirmedKilledAndOnlyThenMarkedTimedOut() {
        long jobId = enqueueCommand("/bin/sleep", List.of("5"), 1);
        long started = System.nanoTime();

        assertThat(loop.runOnce().failed()).containsExactly(jobId);
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertThat(jdbc.queryForMap("SELECT status, exit_code, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "TIMED_OUT").containsEntry("exit_code", null)
                .containsEntry("error_code", "TIMED_OUT");
        assertThat(elapsedMillis).isLessThan(5_000);
    }

    @Test
    void aJobTypeThisRunnerCannotExecuteIsFrozenRatherThanLeftRunningOrDropped() {
        long jobId = enqueueService();
        assertThat(loop.runOnce().unsupported()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code, lease_owner FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "UNKNOWN").containsEntry("error_code", "RUNNER_TYPE_UNSUPPORTED")
                .containsEntry("lease_owner", null);
        assertThat(readLog(jobId)).contains("not executed", "scans roots");
        // The frozen job is not retried by the next pass.
        assertThat(loop.runOnce().claimed()).isZero();
    }

    @Test
    void aScanRegistersTheApplicationsItFindsAndRefreshesThemOnRescan(@TempDir Path root) throws IOException {
        write(root.resolve("web-app/package.json"), """
                {"name": "web-app", "version": "1.0.0", "description": "Demo web app",
                 "dependencies": {"react": "^19.0.0"}, "scripts": {"build": "vite build"}}
                """);
        write(root.resolve("py-tool/requirements.txt"), "flask\n");
        // A dependency directory inside an application is its content, never a project of its own.
        write(root.resolve("web-app/node_modules/dep/package.json"), "{\"name\": \"dep\"}");
        long rootId = registerScanRoot(root);

        long jobId = enqueueScan(rootId);

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        Map<String, Object> webApp = projectRow(rootId, "web-app");
        assertThat(webApp).containsEntry("name", "web-app").containsEntry("ecosystem", "NODE")
                .containsEntry("framework", "React").containsEntry("detected_version", "1.0.0")
                .containsEntry("scan_status", "SUCCEEDED");
        assertThat(webApp.get("last_scanned_at")).isNotNull();
        assertThat(projectRow(rootId, "py-tool")).containsEntry("ecosystem", "PYTHON")
                .containsEntry("framework", "Flask");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM projects WHERE root_id = ?", Long.class, rootId))
                .isEqualTo(2);
        String log = readLog(jobId);
        assertThat(log).contains("scan complete: 2 registered", "registered project web-app (NODE / React)",
                "candidate script: npm run build");

        // A rescan refreshes the very same identity in place: one new version, never a duplicate row.
        Long firstId = ((Number) webApp.get("id")).longValue();
        Long firstVersion = ((Number) webApp.get("version")).longValue();
        long rescan = enqueueScan(rootId);
        assertThat(loop.runOnce().succeeded()).containsExactly(rescan);

        Map<String, Object> refreshed = projectRow(rootId, "web-app");
        assertThat(((Number) refreshed.get("id")).longValue()).isEqualTo(firstId);
        assertThat(((Number) refreshed.get("version")).longValue()).isGreaterThan(firstVersion);
        assertThat(readLog(rescan)).contains("refreshed project web-app",
                "scan complete: 0 registered, 2 refreshed");
    }

    @Test
    void aScanSkipsArchivedProjectsInsteadOfResurrectingThem(@TempDir Path root) throws IOException {
        write(root.resolve("retired-app/package.json"), "{\"name\": \"retired-app\"}");
        write(root.resolve("fresh-app/package.json"), "{\"name\": \"fresh-app\"}");
        long rootId = registerScanRoot(root);
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash, archived, scan_status)
                VALUES (?, 'Retired app', 'retired-app', SHA2('retired-app', 256), b'1', 'PENDING')
                """, rootId);
        long jobId = enqueueScan(rootId);

        assertThat(loop.runOnce().succeeded()).containsExactly(jobId);

        // The archived row keeps its operator-set state: not refreshed, not duplicated, not resurrected.
        Map<String, Object> retired = projectRow(rootId, "retired-app");
        assertThat(retired).containsEntry("name", "Retired app").containsEntry("scan_status", "PENDING");
        assertThat(((Number) retired.get("version")).longValue()).isZero();
        assertThat(jdbc.queryForObject("SELECT archived + 0 FROM projects WHERE id = ?", Integer.class,
                retired.get("id"))).isEqualTo(1);
        assertThat(projectRow(rootId, "fresh-app")).containsEntry("scan_status", "SUCCEEDED");
        assertThat(readLog(jobId)).contains("skipped archived project (retired-app)",
                "scan complete: 1 registered, 0 refreshed, 1 archived skipped");
    }

    @Test
    void aScanIsRefusedWhenTheRequesterIsNoLongerAnAdmin(@TempDir Path root) throws IOException {
        write(root.resolve("app/package.json"), "{\"name\": \"app\"}");
        long rootId = registerScanRoot(root);
        long jobId = enqueueScan(rootId);
        jdbc.update("UPDATE app_users SET enabled = b'0' WHERE username = 'scan-admin'");
        try {
            assertThat(loop.runOnce().failed()).containsExactly(jobId);
            assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                    .containsEntry("status", "FAILED").containsEntry("error_code", "AUTHORIZATION_REVOKED");
            assertThat(readLog(jobId)).contains("refused: AUTHORIZATION_REVOKED");
            // The tree was never walked: nothing was registered.
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM projects WHERE root_id = ?", Long.class, rootId))
                    .isZero();
        } finally {
            jdbc.update("UPDATE app_users SET enabled = b'1' WHERE username = 'scan-admin'");
        }
    }

    @Test
    void aScanOfADisabledRootIsRefusedWithoutRegisteringAnything(@TempDir Path root) throws IOException {
        write(root.resolve("app/package.json"), "{\"name\": \"app\"}");
        long rootId = registerScanRoot(root);
        jdbc.update("UPDATE project_roots SET enabled = b'0' WHERE id = ?", rootId);
        long jobId = enqueueScan(rootId);
        try {
            assertThat(loop.runOnce().failed()).containsExactly(jobId);
            assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                    .containsEntry("status", "FAILED").containsEntry("error_code", "SCAN_ROOT_UNAVAILABLE");
            assertThat(readLog(jobId)).contains("refused: SCAN_ROOT_UNAVAILABLE");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM projects WHERE root_id = ?", Long.class, rootId))
                    .isZero();
        } finally {
            jdbc.update("UPDATE project_roots SET enabled = b'1' WHERE id = ?", rootId);
        }
    }

    @Test
    void aScanOfAVanishedDirectoryIsRefusedInsteadOfInventingResults(@TempDir Path root) throws IOException {
        Path gone = root.resolve("gone");
        Files.createDirectories(gone);
        long rootId = registerScanRoot(gone);
        Files.delete(gone);

        long jobId = enqueueScan(rootId);

        assertThat(loop.runOnce().failed()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "SCAN_ROOT_UNAVAILABLE");
        assertThat(readLog(jobId)).contains("refused: SCAN_ROOT_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM projects WHERE root_id = ?", Long.class, rootId))
                .isZero();
    }

    @Test
    void aScriptDisabledAfterEnqueueIsRefusedAtClaimTime() {
        long jobId = enqueueCommand("/bin/echo", List.of("should-not-run"), 30);
        jdbc.update("UPDATE project_scripts SET enabled = b'0' WHERE id = 1");
        try {
            assertThat(loop.runOnce().failed()).containsExactly(jobId);
            String log = readLog(jobId);
            assertThat(log).contains("refused: the script is disabled or archived");
            assertThat(log).doesNotContain("should-not-run", "# exec ");
            assertThat(jdbc.queryForMap("SELECT status, error_code, exit_code FROM execution_jobs WHERE id = ?", jobId))
                    .containsEntry("status", "FAILED").containsEntry("error_code", "SCRIPT_UNAVAILABLE")
                    .containsEntry("exit_code", null);
        } finally {
            jdbc.update("UPDATE project_scripts SET enabled = b'1' WHERE id = 1");
        }
    }

    @Test
    void reconcileFreezesWorkWhoseHolderDisappeared() throws Exception {
        long jobId = enqueueCommand("/bin/echo", List.of("later"), 30);
        var shortLeases = new JobLeaseService(jdbc, new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                Duration.ofSeconds(1), 3);
        shortLeases.claim("runner-lost", 1);
        Thread.sleep(1_300);

        assertThat(loop.reconcile()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "UNKNOWN").containsEntry("error_code", "LEASE_EXPIRED");
        // After reconciliation the job is not silently re-run.
        assertThat(loop.runOnce().claimed()).isZero();
    }

    @Test
    void aRunningJobCancelledByTheOperatorIsConfirmedStoppedAndOnlyThenMarkedCancelled() throws Exception {
        long jobId = enqueueCommand("/bin/sleep", List.of("30"), 60);
        Process bystander = new ProcessBuilder("/bin/sleep", "30").start();
        try (ExecutorService pass = Executors.newSingleThreadExecutor()) {
            Future<RunnerJobLoop.PassReport> running = pass.submit(loop::runOnce);
            awaitStatus(jobId, "RUNNING");
            jdbc.update("UPDATE execution_jobs SET cancel_requested = b'1' WHERE id = ?", jobId);

            RunnerJobLoop.PassReport report = running.get(20, TimeUnit.SECONDS);

            assertThat(report.failed()).containsExactly(jobId);
            assertThat(jdbc.queryForMap("""
                    SELECT status, error_code, exit_code, lease_owner FROM execution_jobs WHERE id = ?
                    """, jobId)).containsEntry("status", "CANCELLED").containsEntry("error_code", "CANCELLED")
                    .containsEntry("exit_code", null).containsEntry("lease_owner", null);
            assertThat(readLog(jobId)).contains("cancelled after the process was confirmed stopped");
            // The cancel only ever touched the process this pass spawned, never an unrelated one.
            assertThat(bystander.isAlive()).isTrue();
        } finally {
            bystander.destroyForcibly();
        }
    }

    @Test
    void anUnconfirmedCancelIsFrozenAsUnknownAndNeverMarkedCancelled() {
        long jobId = enqueueCommand("/bin/sleep", List.of("1"), 30);
        RunnerJobLoop unconfirmed = loopWith((command, directory, environment, timeout, output, cancelRequested,
                                               started) ->
                new ProcessRunner.Outcome(true, false, true, null, 42L, false, 4_242L, Instant.now(), 1L,
                        "CANCEL_UNCONFIRMED"));

        assertThat(unconfirmed.runOnce().frozen()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("""
                SELECT status, error_code, exit_code, lease_owner FROM execution_jobs WHERE id = ?
                """, jobId)).containsEntry("status", "UNKNOWN").containsEntry("error_code", "CANCEL_UNCONFIRMED")
                .containsEntry("exit_code", null).containsEntry("lease_owner", null);
        assertThat(readLog(jobId)).contains("not confirmed stopped; recorded UNKNOWN");
        // A frozen job is not retried automatically, not even by a healthy loop.
        assertThat(loop.runOnce().claimed()).isZero();
    }

    @Test
    void anUnconfirmedTimeoutIsFrozenAsUnknownAndNeverMarkedTimedOut() {
        long jobId = enqueueCommand("/bin/sleep", List.of("1"), 30);
        RunnerJobLoop unconfirmed = loopWith((command, directory, environment, timeout, output, cancelRequested,
                                               started) ->
                new ProcessRunner.Outcome(true, true, false, null, 42L, false, 4_242L, Instant.now(), 1L,
                        "TIMEOUT_UNCONFIRMED"));

        assertThat(unconfirmed.runOnce().frozen()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code, exit_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "UNKNOWN").containsEntry("error_code", "TIMEOUT_UNCONFIRMED")
                .containsEntry("exit_code", null);
    }

    @Test
    void aDatabaseOutageDuringExecutionNeverAbandonsTheRunningProcess() throws Exception {
        // "started" marks the spawn; "finished" proves the child was allowed to run to its own end.
        Path started = PROJECT_BASE.resolve("proj/outage-started-" + System.nanoTime());
        Path finished = PROJECT_BASE.resolve("proj/outage-finished-" + System.nanoTime());
        long jobId = enqueueCommand("/bin/sh", List.of("-c",
                "touch '" + started + "'; sleep 1; touch '" + finished + "'; sleep 1"), 60);
        var flaky = new CircuitBreakingDataSource(dataSource);
        var brokenJdbc = new JdbcTemplate(flaky);
        var shortLeases = new JobLeaseService(brokenJdbc,
                new TransactionTemplate(new DataSourceTransactionManager(flaky)), Duration.ofSeconds(1), 3);
        RunnerJobLoop flakyLoop = loopWith(new ProcessRunner(), shortLeases, brokenJdbc);

        try (ExecutorService pass = Executors.newSingleThreadExecutor()) {
            Future<RunnerJobLoop.PassReport> running = pass.submit(flakyLoop::runOnce);
            awaitFile(started);
            flaky.breakCircuit();

            // The pass cannot record anything while the database is unreachable and surfaces that error...
            assertThatThrownBy(() -> running.get(20, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(SQLTransientConnectionException.class);
            // ...but only after the child it spawned ran to completion: a lost connection is no reason to drop
            // a live process that nobody would then reap, cancel or verify.
            assertThat(Files.exists(finished)).isTrue();
            flaky.restore();
        }
        // No outcome was invented on the way down...
        assertThat(jdbc.queryForMap("SELECT status, exit_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "RUNNING").containsEntry("exit_code", null);
        // ...and only the expired lease decides: an explicit unknown for a human, never an automatic re-run.
        assertThat(new JobRecoveryService(jdbc).freezeExpiredLeases(10)).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "UNKNOWN").containsEntry("error_code", "LEASE_EXPIRED");
        assertThat(flakyLoop.runOnce().claimed()).isZero();
    }

    @Test
    void aSplitHolderCannotOverwriteAnOutcomeFrozenAfterItsLeaseExpired() throws Exception {
        long jobId = enqueueCommand("/bin/sleep", List.of("2"), 60);
        var shortLeases = new JobLeaseService(jdbc,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), Duration.ofSeconds(1), 3);
        RunnerJobLoop splitLoop = loopWith(new ProcessRunner(), shortLeases, jdbc);

        try (ExecutorService pass = Executors.newSingleThreadExecutor()) {
            Future<RunnerJobLoop.PassReport> split = pass.submit(splitLoop::runOnce);
            awaitStatus(jobId, "RUNNING");
            awaitLeaseExpiry(jobId);

            // Recovery declares the holder lost while its process is, in fact, still running...
            assertThat(new JobRecoveryService(jdbc).freezeExpiredLeases(10)).containsExactly(jobId);

            // ...and the late write-back is refused, so the frozen verdict is never overwritten by a stale holder.
            assertThat(split.get(20, TimeUnit.SECONDS).frozen()).containsExactly(jobId);
        }
        assertThat(jdbc.queryForMap("""
                SELECT status, error_code, exit_code, lease_owner FROM execution_jobs WHERE id = ?
                """, jobId)).containsEntry("status", "UNKNOWN").containsEntry("error_code", "LEASE_EXPIRED")
                .containsEntry("exit_code", null).containsEntry("lease_owner", null);
        // The log carries the identity captured from the live handle, so a human can verify the process is gone.
        assertThat(readLog(jobId)).containsPattern("(?m)^# pid \\d+ started \\S+$");
        assertThat(splitLoop.runOnce().claimed()).isZero();
    }

    /** Waits until the child has actually started, so what follows really happens while it runs. */
    private void awaitFile(Path marker) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(marker)) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Marker " + marker + " was never created");
    }

    /** Waits until the database clock says the lease expired, so recovery can act on it. */
    private void awaitLeaseExpiry(long jobId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            Long expired = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM execution_jobs WHERE id = ? AND lease_until < CURRENT_TIMESTAMP(6)
                    """, Long.class, jobId);
            if (expired != null && expired == 1L) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("The lease for job " + jobId + " never expired");
    }

    /** Waits until the pass has committed the job as claimed, so a cancel lands while the process runs. */
    private void awaitStatus(long jobId, String status) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            String current = jdbc.queryForObject("SELECT status FROM execution_jobs WHERE id = ?", String.class, jobId);
            if (status.equals(current)) {
                return;
            }
            Thread.sleep(25);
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

    private long enqueueCommand(String executable, List<String> argv, int timeoutSeconds) {
        String payload = json.writeValueAsString(Map.of("executable", executable, "argv", argv,
                "cwdRelativePath", ".", "timeoutSeconds", timeoutSeconds, "versionNo", 1));
        long scriptId = jdbc.queryForObject("SELECT id FROM project_scripts", Long.class);
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions", Long.class);
        long requester = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, script_id, script_version_id, type, status, payload,
                    requested_by, idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, 'COMMAND', 'QUEUED', ?, ?, ?, ?, SHA2(?, 256), 'trace-loop', CURRENT_TIMESTAMP(6))
                """, projectId, scriptId, versionId, payload, requester, "project:" + projectId,
                "loop-" + System.nanoTime(), executable);
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    /** A job type this runner stage still does not execute: service supervision belongs to a later stage. */
    private long enqueueService() {
        long scriptId = jdbc.queryForObject("SELECT id FROM project_scripts", Long.class);
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions", Long.class);
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, script_id, script_version_id, type, status,
                    payload, requested_by, idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, 'SERVICE', 'QUEUED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-service',
                    CURRENT_TIMESTAMP(6))
                """, projectId, scriptId, versionId, userIdOf("requester"), "project:" + projectId,
                "service-" + System.nanoTime(), "service");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    /** One queued root scan, exactly as the API enqueues it: the root scope and an ADMIN requester. */
    private long enqueueScan(long rootId) {
        jdbc.update("""
                INSERT INTO execution_jobs (root_id, type, status, payload, requested_by, idempotency_scope,
                    idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 'SCAN', 'QUEUED', '{}', ?, CONCAT('root:', ?), ?, SHA2(?, 256), 'trace-scan',
                    CURRENT_TIMESTAMP(6))
                """, rootId, userIdOf("scan-admin"), rootId, "scan-" + System.nanoTime(), "scan");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    /** A fresh registered root over its own directory, so each scan test stays isolated from the others. */
    private long registerScanRoot(Path directory) {
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES (?, ?, SHA2(?, 256), ?)
                """, "Scan root " + directory.getFileName(), directory.toString(), directory.toString(),
                userIdOf("scan-admin"));
        return jdbc.queryForObject("SELECT MAX(id) FROM project_roots", Long.class);
    }

    private long userIdOf(String username) {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = ?", Long.class, username);
    }

    private Map<String, Object> projectRow(long rootId, String relativePath) {
        return jdbc.queryForMap("""
                SELECT id, name, ecosystem, framework, scan_status, detected_version, version, last_scanned_at
                FROM projects WHERE root_id = ? AND path_hash = SHA2(?, 256)
                """, rootId, relativePath);
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /** A connection boundary that can be switched off mid-test to simulate the database becoming unreachable. */
    private static final class CircuitBreakingDataSource extends DelegatingDataSource {
        private final AtomicBoolean broken = new AtomicBoolean();

        CircuitBreakingDataSource(DataSource delegate) {
            super(delegate);
        }

        void breakCircuit() {
            broken.set(true);
        }

        void restore() {
            broken.set(false);
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (broken.get()) {
                throw new SQLTransientConnectionException("Simulated database outage");
            }
            return super.getConnection();
        }
    }
}
