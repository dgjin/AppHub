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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The deployment build stage against real MySQL: one frozen payload builds one artifact, only a complete
 * verified artifact becomes an immutable release, and a successful build hands the release to the
 * switchover - the deployment only reaches SUCCEEDED once the new instance really answers its health
 * path. A failed build never touches a running instance.
 */
@Testcontainers
class DeploymentBuildMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_build_test")
            .withUsername("apphub_build")
            .withPassword("isolated-build-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    /** The base tree, logs and the artifact store are shared; immutable version rows cannot be recreated. */
    private static final Path PROJECT_BASE = createDirectory("apphub-build-base");
    private static final Path LOG_DIRECTORY = createDirectory("apphub-build-logs");
    private static final Path ARTIFACT_DIRECTORY = createDirectory("apphub-build-artifacts");
    private static final Path HEALTH_SERVER_SOURCE = TestHealthServer.writeSource(PROJECT_BASE);
    private static final String BUILD_DIGEST = "ab".repeat(32);
    private static final String START_DIGEST = "cd".repeat(32);

    private final ObjectMapper json = new ObjectMapper();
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
        // Only queue rows are cleared: immutable versions and verified releases can never be deleted. The
        // execution lease is cleared first because its pointer references execution_jobs.
        jdbc.update("UPDATE deployment_targets SET active_job_id = NULL");
        jdbc.update("DELETE FROM deployments");
        jdbc.update("DELETE FROM service_instances");
        jdbc.update("DELETE FROM execution_jobs");
        ensureBaseFixtures();
        loop = loopWith(new ProcessRunner(), 4);
    }

    /** Every process this test recorded is stopped through its verified identity, never by name or port. */
    @AfterEach
    void stopRecordedInstances() {
        for (RecordedProcess process : jdbc.query("""
                SELECT pid, process_started_at, host_boot_id FROM service_instances
                WHERE pid IS NOT NULL AND status <> 'STOPPED'
                """, (rs, rowNum) -> new RecordedProcess(rs.getLong("pid"), rs.getTimestamp("process_started_at"),
                rs.getString("host_boot_id")))) {
            ManagedProcessStopper.stop(process.pid(), process.startedAt().toInstant(), process.bootId());
        }
    }

    /** A loop whose process boundary is supplied, so unconfirmable stops can be exercised deterministically. */
    private RunnerJobLoop loopWith(ProcessLauncher launcher, int maxJobsPerPass) {
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var leases = new JobLeaseService(jdbc, transactions, Duration.ofSeconds(30), 3);
        var logs = new JobLogStore(LOG_DIRECTORY.toString());
        var targetLeases = new TargetLeaseService(jdbc);
        var healthProbe = new HealthProbe();
        return new RunnerJobLoop(jdbc, leases, new JobRecoveryService(jdbc), logs,
                launcher, json,
                new RunnerProperties("runner-test", 30, maxJobsPerPass, "/usr/bin:/bin", List.of(),
                        LOG_DIRECTORY.toString(), JobLogStore.DEFAULT_MAX_BYTES, ARTIFACT_DIRECTORY.toString(),
                        ArtifactStore.DEFAULT_QUOTA_BYTES, false, 5, 10),
                new ArtifactStore(ARTIFACT_DIRECTORY.toString()), targetLeases, healthProbe,
                new ServiceSwitchover(jdbc, logs, new ServiceLauncher(), healthProbe, targetLeases, json));
    }

    private Long activeJobOf(Fixture fixture) {
        return jdbc.queryForObject("SELECT active_job_id FROM deployment_targets WHERE id = ?", Long.class,
                fixture.targetId());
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
                VALUES (1, 'Build root', ?, SHA2(?, 256), ?)
                """, PROJECT_BASE.toString(), PROJECT_BASE.toString(), requesterId());
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('runner-test', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                """);
    }

    @Test
    void aSuccessfulBuildPublishesOneVerifiedReleaseAndTheSwitchoverMakesItActive() throws IOException {
        Fixture fixture = newFixture("publish", "mkdir -p dist && printf built-artifact-v1 > dist/app.bin",
                "dist/app.bin");
        long jobId = enqueueDeploy(fixture, "v1.0.0", true);

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.succeeded()).containsExactly(jobId);
        Map<String, Object> release = jdbc.queryForMap("""
                SELECT version_label, source_revision, artifact_digest, storage_key, build_script_version_id,
                    start_script_version_id, config_version_id, verified
                FROM releases WHERE target_id = ?
                """, fixture.targetId());
        assertThat(release).containsEntry("version_label", "v1.0.0")
                .containsEntry("source_revision", BUILD_DIGEST)
                .containsEntry("storage_key", fixture.projectId() + "/" + fixture.targetId() + "/v1.0.0/" + jobId + ".bin")
                .containsEntry("build_script_version_id", fixture.buildVersionId())
                .containsEntry("start_script_version_id", fixture.startVersionId())
                .containsEntry("config_version_id", fixture.configVersionId())
                .containsEntry("verified", true);
        // The recorded digest describes exactly the bytes the store holds, not the builder's word for it.
        Path stored = ARTIFACT_DIRECTORY.resolve((String) release.get("storage_key"));
        assertThat(Files.readString(stored)).isEqualTo("built-artifact-v1");
        assertThat(release.get("artifact_digest")).isEqualTo(sha256(stored));
        assertThat(jdbc.queryForMap("SELECT status, exit_code, lease_owner FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "SUCCEEDED").containsEntry("exit_code", 0).containsEntry("lease_owner", null);
        long releaseId = jdbc.queryForObject("SELECT id FROM releases WHERE target_id = ?", Long.class,
                fixture.targetId());
        // The deployment succeeded only after a real instance answered: it points at that release and instance.
        Map<String, Object> deployment = jdbc.queryForMap("""
                SELECT status, error_code, release_id, previous_release_id, service_instance_id FROM deployments
                WHERE job_id = ?
                """, jobId);
        assertThat(deployment).containsEntry("status", "SUCCEEDED").containsEntry("error_code", null)
                .containsEntry("release_id", releaseId).containsEntry("previous_release_id", null);
        assertThat(jdbc.queryForObject("SELECT started_at IS NOT NULL FROM deployments WHERE job_id = ?",
                Boolean.class, jobId)).isTrue();
        long instanceId = ((Number) deployment.get("service_instance_id")).longValue();
        // The pointer moved behind the confirmed health of the instance this job really spawned.
        assertThat(jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?", Long.class,
                fixture.targetId())).isEqualTo(releaseId);
        assertThat(jdbc.queryForMap("SELECT status, desired_state, health_status, port FROM service_instances WHERE id = ?",
                instanceId)).containsEntry("status", "RUNNING").containsEntry("desired_state", "RUNNING")
                .containsEntry("health_status", "UP").containsEntry("port", fixture.port());
        assertThat(recordedProcessState(instanceId)).isEqualTo(ManagedProcessVerifier.State.ALIVE);
        // The first deploy had no old instance to stop, so the measured downtime is exactly zero.
        String log = readLog(jobId);
        assertThat(log).contains("# switching to release v1.0.0").contains("healthy; active pointer switched")
                .contains("downtime 0ms");
        // The target lease is released once the confirmed terminal write-back stands.
        assertThat(activeJobOf(fixture)).isNull();
        assertThat(readLog(jobId)).contains("# build /bin/sh -c mkdir -p dist");
    }

    @Test
    void aFailingBuildLeavesTheActiveReleaseUntouchedAndPublishesNothing() {
        Fixture fixture = newFixture("failed", "mkdir -p dist; printf partial > dist/app.bin; exit 3", "dist/app.bin");
        long previous = previousRelease(fixture, "v0.9.0");
        jdbc.update("UPDATE deployment_targets SET active_release_id = ? WHERE id = ?", previous, fixture.targetId());
        long jobId = enqueueDeploy(fixture, "v1.0.0", true);

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.failed()).containsExactly(jobId);
        assertThat(jdbc.queryForMap("SELECT status, exit_code, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("exit_code", 3)
                .containsEntry("error_code", "NONZERO_EXIT");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "NONZERO_EXIT");
        // The old instance pointer is exactly where it was, and a partially produced artifact was never stored.
        assertThat(jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?", Long.class,
                fixture.targetId())).isEqualTo(previous);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                fixture.targetId())).isEqualTo(1);
        assertThat(storedArtifactExists(fixture, "v1.0.0", jobId)).isFalse();
        // A confirmed failure is a terminal write-back, so the target lease is released as well.
        assertThat(activeJobOf(fixture)).isNull();
    }

    @Test
    void aMissingOrEmptyArtifactIsRefusedInsteadOfBeingRegisteredAsARelease() {
        Fixture missing = newFixture("missing", "true", "dist/app.bin");
        long missingJob = enqueueDeploy(missing, "v1.0.0", true);
        Fixture empty = newFixture("empty", "mkdir -p dist && : > dist/app.bin", "dist/app.bin");
        long emptyJob = enqueueDeploy(empty, "v1.0.0", true);

        assertThat(loop.runOnce().failed()).containsExactlyInAnyOrder(missingJob, emptyJob);

        for (Map.Entry<Fixture, Long> each : List.of(Map.entry(missing, missingJob), Map.entry(empty, emptyJob))) {
            Fixture fixture = each.getKey();
            long jobId = each.getValue();
            assertThat(jdbc.queryForMap("SELECT status, exit_code, error_code FROM execution_jobs WHERE id = ?", jobId))
                    .containsEntry("status", "FAILED").containsEntry("exit_code", 0)
                    .containsEntry("error_code", "ARTIFACT_MISSING");
            assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                    .containsEntry("status", "FAILED").containsEntry("error_code", "ARTIFACT_MISSING");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                    fixture.targetId())).isZero();
            assertThat(storedArtifactExists(fixture, "v1.0.0", jobId)).isFalse();
            assertThat(readLog(jobId)).contains("refused to publish: ARTIFACT_MISSING");
        }
    }

    @Test
    void aLabelAlreadyRegisteredForTheTargetIsRefusedAfterTheBuildButBeforeStoring() {
        Fixture fixture = newFixture("taken", "mkdir -p dist && printf built > dist/app.bin", "dist/app.bin");
        previousRelease(fixture, "v1.0.0");
        long jobId = enqueueDeploy(fixture, "v1.0.0", true);

        assertThat(loop.runOnce().failed()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, exit_code, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("exit_code", 0)
                .containsEntry("error_code", "RELEASE_EXISTS");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "RELEASE_EXISTS");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                fixture.targetId())).isEqualTo(1);
        // The build really produced a complete artifact, but the occupied label refuses publication first.
        assertThat(storedArtifactExists(fixture, "v1.0.0", jobId)).isFalse();
        assertThat(readLog(jobId)).contains("refused to publish: RELEASE_EXISTS");
    }

    @Test
    void aBuildScriptWithdrawnAfterEnqueueIsRefusedBeforeSpawning() {
        Fixture fixture = newFixture("withdrawn", "mkdir -p dist && printf built > dist/app.bin", "dist/app.bin");
        long jobId = enqueueDeploy(fixture, "v1.0.0", true);
        jdbc.update("UPDATE project_scripts SET enabled = b'0' WHERE id = ?", fixture.buildScriptId());

        assertThat(loop.runOnce().failed()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, exit_code, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("exit_code", null)
                .containsEntry("error_code", "SCRIPT_UNAVAILABLE");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "SCRIPT_UNAVAILABLE");
        // Nothing was spawned, so the deployment never even started.
        assertThat(jdbc.queryForObject("SELECT started_at FROM deployments WHERE job_id = ?",
                java.sql.Timestamp.class, jobId)).isNull();
        String log = readLog(jobId);
        assertThat(log).contains("refused: the build script is disabled or archived").doesNotContain("# build ");
        assertThat(storedArtifactExists(fixture, "v1.0.0", jobId)).isFalse();
    }

    @Test
    void aDeployJobWithoutItsDeploymentRowIsRefusedBeforeSpawning() {
        Fixture fixture = newFixture("orphan", "mkdir -p dist && printf built > dist/app.bin", "dist/app.bin");
        long jobId = enqueueDeploy(fixture, "v1.0.0", false);

        assertThat(loop.runOnce().failed()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "DEPLOYMENT_ROW_MISSING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deployments WHERE job_id = ?", Integer.class, jobId))
                .isZero();
        assertThat(readLog(jobId)).doesNotContain("# build ");
        assertThat(storedArtifactExists(fixture, "v1.0.0", jobId)).isFalse();
    }

    @Test
    void aPayloadWithoutItsFrozenLabelIsRefusedBeforeSpawning() {
        Fixture fixture = newFixture("incomplete", "mkdir -p dist && printf built > dist/app.bin", "dist/app.bin");
        Map<String, Object> incomplete = new LinkedHashMap<>();
        incomplete.put("targetId", Long.toString(fixture.targetId()));
        incomplete.put("artifactPath", fixture.artifactPath());
        incomplete.put("executable", "/bin/sh");
        incomplete.put("cwdRelativePath", ".");
        incomplete.put("timeoutSeconds", 60);
        incomplete.put("argv", List.of("-c", fixture.buildBody()));
        long jobId = insertDeployJob(fixture, "v0.0.0", json.writeValueAsString(incomplete), true);

        assertThat(loop.runOnce().failed()).containsExactly(jobId);

        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "DEPLOY_PAYLOAD_INCOMPLETE");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "DEPLOY_PAYLOAD_INCOMPLETE");
        assertThat(readLog(jobId)).doesNotContain("# build ");
    }

    @Test
    void aCancelledBuildIsConfirmedStoppedAndNeverPublishes() throws Exception {
        Fixture fixture = newFixture("cancelled", "sleep 30", "dist/app.bin");
        long jobId = enqueueDeploy(fixture, "v1.0.0", true);

        try (ExecutorService pass = Executors.newSingleThreadExecutor()) {
            Future<RunnerJobLoop.PassReport> running = pass.submit(loop::runOnce);
            awaitStatus(jobId, "RUNNING");
            jdbc.update("UPDATE execution_jobs SET cancel_requested = b'1' WHERE id = ?", jobId);

            RunnerJobLoop.PassReport report = running.get(20, TimeUnit.SECONDS);

            assertThat(report.failed()).containsExactly(jobId);
        }
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", jobId))
                .containsEntry("status", "CANCELLED").containsEntry("error_code", "CANCELLED");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", jobId))
                .containsEntry("status", "CANCELLED").containsEntry("error_code", "CANCELLED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                fixture.targetId())).isZero();
        assertThat(storedArtifactExists(fixture, "v1.0.0", jobId)).isFalse();
    }

    @Test
    void aTargetHeldByAnotherDeployRefusesTheSecondOneBeforeSpawning() {
        Fixture fixture = newFixture("busy", "mkdir -p dist && printf built > dist/app.bin", "dist/app.bin");
        long holderJob = enqueueDeploy(fixture, "v0.1.0", true);
        long contenderJob = enqueueDeploy(fixture, "v1.0.0", true);
        // An in-flight deploy of the same target already took the execution lease, held by another runner.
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

        RunnerJobLoop.PassReport report = loop.runOnce();

        assertThat(report.failed()).containsExactly(contenderJob);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", contenderJob))
                .containsEntry("status", "FAILED").containsEntry("error_code", "TARGET_BUSY");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", contenderJob))
                .containsEntry("status", "FAILED").containsEntry("error_code", "TARGET_BUSY");
        // Refused before spawning: the contender never built anything or started the deployment.
        assertThat(jdbc.queryForObject("SELECT started_at FROM deployments WHERE job_id = ?",
                java.sql.Timestamp.class, contenderJob)).isNull();
        assertThat(readLog(contenderJob)).contains("refused before spawn: TARGET_BUSY").doesNotContain("# build ");
        // The holder's lease stands untouched, and the holder is still running.
        assertThat(activeJobOf(fixture)).isEqualTo(holderJob);
        assertThat(jdbc.queryForObject("SELECT status FROM execution_jobs WHERE id = ?", String.class, holderJob))
                .isEqualTo("RUNNING");
    }

    @Test
    void anUnconfirmedStopKeepsTheTargetLeaseAndBlocksTheNextDeploy() {
        Fixture fixture = newFixture("frozen", "sleep 30", "dist/app.bin");
        long frozenJob = enqueueDeploy(fixture, "v1.0.0", true);
        long blockedJob = enqueueDeploy(fixture, "v1.1.0", true);
        RunnerJobLoop unconfirmed = loopWith((command, directory, environment, timeout, output, cancelRequested,
                                               started) -> new ProcessRunner.Outcome(true, false, true, null, 42L,
                false, 4_242L, Instant.now(), 1L, "CANCEL_UNCONFIRMED"), 1);

        // The stop is never confirmed: the job freezes as UNKNOWN and the target lease is kept.
        assertThat(unconfirmed.runOnce().frozen()).containsExactly(frozenJob);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", frozenJob))
                .containsEntry("status", "UNKNOWN").containsEntry("error_code", "CANCEL_UNCONFIRMED");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", frozenJob))
                .containsEntry("status", "UNKNOWN").containsEntry("error_code", "CANCEL_UNCONFIRMED");
        assertThat(activeJobOf(fixture)).isEqualTo(frozenJob);

        // A frozen target does not accept a concurrent takeover: the next deploy is refused before spawning.
        assertThat(loop.runOnce().failed()).containsExactly(blockedJob);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", blockedJob))
                .containsEntry("status", "FAILED").containsEntry("error_code", "TARGET_BUSY");
        assertThat(readLog(blockedJob)).contains("refused before spawn: TARGET_BUSY").doesNotContain("# build ");
        assertThat(activeJobOf(fixture)).isEqualTo(frozenJob);
    }

    @Test
    void twoConcurrentDeploysOfOneTargetProduceExactlyOneWinner() throws Exception {
        Fixture fixture = newFixture("race", "mkdir -p dist && sleep 2 && printf built > dist/app.bin",
                "dist/app.bin");
        long first = enqueueDeploy(fixture, "v1.0.0", true);
        long second = enqueueDeploy(fixture, "v1.1.0", true);
        // Two independent runner passes, one job each, released from the same barrier onto one target.
        RunnerJobLoop loopA = loopWith(new ProcessRunner(), 1);
        RunnerJobLoop loopB = loopWith(new ProcessRunner(), 1);
        CyclicBarrier start = new CyclicBarrier(2);

        List<RunnerJobLoop.PassReport> reports = new ArrayList<>();
        try (ExecutorService passes = Executors.newFixedThreadPool(2)) {
            List<Future<RunnerJobLoop.PassReport>> futures = List.of(
                    passes.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        return loopA.runOnce();
                    }),
                    passes.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        return loopB.runOnce();
                    }));
            for (Future<RunnerJobLoop.PassReport> future : futures) {
                reports.add(future.get(60, TimeUnit.SECONDS));
            }
        }

        List<Long> succeeded = reports.stream().flatMap(report -> report.succeeded().stream()).toList();
        List<Long> failed = reports.stream().flatMap(report -> report.failed().stream()).toList();
        assertThat(succeeded).hasSize(1);
        assertThat(failed).hasSize(1);
        assertThat(Set.of(succeeded.get(0), failed.get(0))).isEqualTo(Set.of(first, second));
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", succeeded.get(0)))
                .containsEntry("status", "SUCCEEDED").containsEntry("error_code", null);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", succeeded.get(0)))
                .containsEntry("status", "SUCCEEDED").containsEntry("error_code", null);
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM execution_jobs WHERE id = ?", failed.get(0)))
                .containsEntry("status", "FAILED").containsEntry("error_code", "TARGET_BUSY");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM deployments WHERE job_id = ?", failed.get(0)))
                .containsEntry("status", "FAILED").containsEntry("error_code", "TARGET_BUSY");
        // Exactly one release was published and the loser left nothing behind; the lease ends free.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM releases WHERE target_id = ?", Integer.class,
                fixture.targetId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM service_instances WHERE target_id = ?", Integer.class,
                fixture.targetId())).isEqualTo(1);
        assertThat(activeJobOf(fixture)).isNull();
    }

    /** Waits until the pass has committed the job as claimed, so a cancel lands while the build runs. */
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

    private boolean storedArtifactExists(Fixture fixture, String label, long jobId) {
        return Files.exists(ARTIFACT_DIRECTORY.resolve(
                ArtifactStore.storageKey(fixture.projectId(), fixture.targetId(), label, jobId)));
    }

    /** One isolated project tree with its approved build/start versions, a target and a configuration. */
    private Fixture newFixture(String tag, String buildBody, String artifactPath) {
        String relativePath = "proj-" + tag;
        try {
            Files.createDirectories(PROJECT_BASE.resolve(relativePath));
        } catch (IOException unreadable) {
            throw new IllegalStateException("Unable to create the project directory", unreadable);
        }
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (1, ?, ?, SHA2(?, 256))
                """, "Build " + tag, relativePath, relativePath);
        long projectId = jdbc.queryForObject("SELECT id FROM projects WHERE relative_path = ?", Long.class,
                relativePath);
        grantDeployCapabilities(projectId);
        long buildScriptId = insertScript(projectId, "build-" + tag, "/bin/sh",
                json.writeValueAsString(List.of("-c", buildBody)), "COMMAND", BUILD_DIGEST);
        long buildVersionId = versionIdOf(projectId, buildScriptId);
        // The start plan really serves the registered health path, so a switchover is proven by an answer.
        int port = reservedFreePort();
        long startScriptId = insertScript(projectId, "start-" + tag, TestHealthServer.javaExecutable(),
                json.writeValueAsString(TestHealthServer.args(HEALTH_SERVER_SOURCE, port, "/health")), "SERVICE",
                START_DIGEST);
        long startVersionId = versionIdOf(projectId, startScriptId);
        long configVersionId = insertConfig(projectId);
        jdbc.update("""
                INSERT INTO deployment_targets (project_id, environment, driver, build_script_version_id,
                    start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, version)
                VALUES (?, 'DEVELOPMENT', 'LOCAL_PROCESS', ?, ?, ?, ?, '/health', 30, 0)
                """, projectId, buildVersionId, startVersionId, artifactPath, port);
        long targetId = jdbc.queryForObject("SELECT id FROM deployment_targets WHERE project_id = ?", Long.class,
                projectId);
        return new Fixture(projectId, targetId, buildScriptId, buildVersionId, startVersionId, configVersionId,
                artifactPath, buildBody, port);
    }

    /** One approved DEPLOY version with a pinned head, so a test can later withdraw its approval. */
    private long insertScript(long projectId, String name, String executable, String argsJson, String kind,
                              String digest) {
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
                    '.', ?, 'DEPLOY', 60, ?, 'k', ?, CURRENT_TIMESTAMP(6))
                """, projectId, scriptId, executable, argsJson, kind, digest, requesterId());
        long versionId = versionIdOf(projectId, scriptId);
        jdbc.update("""
                UPDATE project_scripts SET current_version_id = ?, enabled = b'1', version = version + 1
                WHERE id = ?
                """, versionId, scriptId);
        return scriptId;
    }

    private long insertConfig(long projectId) {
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

    /** A verified release that was already live for the target before this stage runs. */
    private long previousRelease(Fixture fixture, String label) {
        jdbc.update("""
                INSERT INTO releases (project_id, target_id, version_label, source_revision, artifact_digest,
                    storage_key, build_script_version_id, start_script_version_id, config_version_id, verified,
                    created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, b'1', CURRENT_TIMESTAMP(6))
                """, fixture.projectId(), fixture.targetId(), label, BUILD_DIGEST, "f".repeat(64),
                fixture.projectId() + "/" + fixture.targetId() + "/" + label + "/previous.bin",
                fixture.buildVersionId(), fixture.startVersionId(), fixture.configVersionId());
        return jdbc.queryForObject("SELECT id FROM releases WHERE target_id = ? AND version_label = ?", Long.class,
                fixture.targetId(), label);
    }

    private long enqueueDeploy(Fixture fixture, String label, boolean withDeployment) {
        return insertDeployJob(fixture, label, deployPayload(fixture, label), withDeployment);
    }

    private String deployPayload(Fixture fixture, String label) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("targetId", Long.toString(fixture.targetId()));
        payload.put("version", label);
        payload.put("artifactPath", fixture.artifactPath());
        payload.put("buildScriptVersionId", Long.toString(fixture.buildVersionId()));
        payload.put("executable", "/bin/sh");
        payload.put("cwdRelativePath", ".");
        payload.put("timeoutSeconds", 60);
        payload.put("argv", List.of("-c", fixture.buildBody()));
        payload.put("configVersionId", Long.toString(fixture.configVersionId()));
        return json.writeValueAsString(payload);
    }

    private long insertDeployJob(Fixture fixture, String label, String payload, boolean withDeployment) {
        long requester = requesterId();
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, ?, ?, 'DEPLOY', 'QUEUED', ?, ?, ?, ?, SHA2(?, 256), 'trace-build',
                    CURRENT_TIMESTAMP(6))
                """, fixture.projectId(), fixture.targetId(), fixture.buildVersionId(), fixture.startVersionId(),
                fixture.configVersionId(), payload, requester, "project:" + fixture.projectId(),
                "build-" + System.nanoTime(), label);
        long jobId = jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
        if (withDeployment) {
            jdbc.update("""
                    INSERT INTO deployments (project_id, target_id, job_id, config_version_id, operation, status,
                        requested_by, created_at)
                    VALUES (?, ?, ?, ?, 'DEPLOY', 'QUEUED', ?, CURRENT_TIMESTAMP(6))
                    """, fixture.projectId(), fixture.targetId(), jobId, fixture.configVersionId(), requester);
        }
        return jobId;
    }

    private long versionIdOf(long projectId, long scriptId) {
        return jdbc.queryForObject("SELECT id FROM script_versions WHERE project_id = ? AND script_id = ?",
                Long.class, projectId, scriptId);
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

    /** A port that was bound and released again, so a fixture's health server can bind it for real. */
    private static int reservedFreePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException unavailable) {
            throw new IllegalStateException("Unable to reserve a free loopback port", unavailable);
        }
    }

    private static String sha256(Path file) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (IOException unreadable) {
            throw new IllegalStateException("Unable to digest " + file, unreadable);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private record Fixture(long projectId, long targetId, long buildScriptId, long buildVersionId,
                           long startVersionId, long configVersionId, String artifactPath, String buildBody,
                           int port) {
    }

    private record RecordedProcess(long pid, java.sql.Timestamp startedAt, String bootId) {
    }
}
