package dev.apphub.core.release;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Target leasing and active-release CAS against real MySQL 8.4: one exclusive holder per target, a lease its
 * holder releases or re-acquires after a requeue, a null-safe compare-and-set for the active release, a
 * recovery sweep that only recycles leases whose job recorded a confirmed terminal outcome, and no
 * interference with the target's optimistic-lock version column.
 */
@Testcontainers
class TargetLeaseServiceMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_target_lease_test")
            .withUsername("apphub_target_lease")
            .withPassword("isolated-target-lease-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private JdbcTemplate jdbc;
    private TargetLeaseService leases;
    private Fixture fixture;
    private long jobA;
    private long jobB;
    private long releaseA;
    private long releaseB;

    @BeforeEach
    void setUp() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword()));
        leases = new TargetLeaseService(jdbc);
        ensureBaseFixtures();
        // Immutable version and release rows can never be deleted, so every test runs on a fresh project.
        fixture = newFixture("main");
        jobA = insertJob(fixture, "RUNNING");
        jobB = insertJob(fixture, "RUNNING");
        releaseA = insertRelease(fixture, "v1.0.0");
        releaseB = insertRelease(fixture, "v1.1.0");
    }

    @Test
    void aLeaseIsExclusiveAndOnlyItsHolderReleasesOrReacquiresIt() {
        long project = fixture.projectId();
        long target = fixture.targetId();
        assertThat(leases.acquire(project, target, jobA)).isTrue();
        assertThat(activeJob()).isEqualTo(jobA);

        // Another job can neither take nor release it, while the same job may re-acquire it after a requeue.
        assertThat(leases.acquire(project, target, jobB)).isFalse();
        assertThat(leases.release(project, target, jobB)).isFalse();
        assertThat(activeJob()).isEqualTo(jobA);
        assertThat(leases.acquire(project, target, jobA)).isTrue();

        assertThat(leases.release(project, target, jobA)).isTrue();
        assertThat(activeJob()).isNull();
        assertThat(leases.release(project, target, jobA)).isFalse();
    }

    @Test
    void twoConcurrentClaimsOfOneTargetProduceExactlyOneHolder() throws Exception {
        long project = fixture.projectId();
        long target = fixture.targetId();
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> first = () -> {
                start.await(10, TimeUnit.SECONDS);
                return leases.acquire(project, target, jobA);
            };
            Callable<Boolean> second = () -> {
                start.await(10, TimeUnit.SECONDS);
                return leases.acquire(project, target, jobB);
            };
            var a = pool.submit(first);
            var b = pool.submit(second);
            assertThat(List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(activeJob()).isIn(jobA, jobB);
    }

    @Test
    void switchingTheActiveReleaseIsANullSafeCompareAndSet() {
        long project = fixture.projectId();
        long target = fixture.targetId();

        assertThat(leases.switchActiveRelease(project, target, null, releaseA)).isTrue();
        assertThat(activeRelease()).isEqualTo(releaseA);
        assertThat(leases.switchActiveRelease(project, target, releaseA, releaseB)).isTrue();
        assertThat(activeRelease()).isEqualTo(releaseB);

        // A stale expectation changes nothing, including a stale null against an occupied pointer.
        assertThat(leases.switchActiveRelease(project, target, releaseA, releaseA)).isFalse();
        assertThat(leases.switchActiveRelease(project, target, null, releaseB)).isFalse();
        assertThat(activeRelease()).isEqualTo(releaseB);
    }

    @Test
    void twoConcurrentSwitchesFromOneExpectationProduceExactlyOneWinner() throws Exception {
        long project = fixture.projectId();
        long target = fixture.targetId();
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> first = () -> {
                start.await(10, TimeUnit.SECONDS);
                return leases.switchActiveRelease(project, target, null, releaseA);
            };
            Callable<Boolean> second = () -> {
                start.await(10, TimeUnit.SECONDS);
                return leases.switchActiveRelease(project, target, null, releaseB);
            };
            var a = pool.submit(first);
            var b = pool.submit(second);
            assertThat(List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(activeRelease()).isIn(releaseA, releaseB);
    }

    @Test
    void recoveryRecyclesOnlyLeasesWhoseJobRecordedAConfirmedTerminalOutcome() {
        List<String> recycled = List.of("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT");
        Map<String, Long> targets = new LinkedHashMap<>();
        for (String status : List.of("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT", "UNKNOWN", "RUNNING",
                "QUEUED")) {
            Fixture each = newFixture("status-" + status.toLowerCase(Locale.ROOT));
            long jobId = insertJob(each, status);
            jdbc.update("UPDATE deployment_targets SET active_job_id = ? WHERE id = ?", jobId, each.targetId());
            targets.put(status, each.targetId());
        }

        assertThat(leases.releaseTerminalLeases()).isEqualTo(4);

        targets.forEach((status, targetId) -> {
            Long holder = jdbc.queryForObject("SELECT active_job_id FROM deployment_targets WHERE id = ?",
                    Long.class, targetId);
            if (recycled.contains(status)) {
                assertThat(holder).as(status).isNull();
            } else {
                assertThat(holder).as(status).isNotNull();
            }
        });
    }

    @Test
    void leaseAndPointerWritesNeverAdvanceTheTargetOptimisticLockVersion() {
        long project = fixture.projectId();
        long target = fixture.targetId();

        leases.acquire(project, target, jobA);
        leases.switchActiveRelease(project, target, null, releaseA);
        leases.release(project, target, jobA);
        leases.switchActiveRelease(project, target, releaseA, releaseB);

        assertThat(jdbc.queryForObject("SELECT version FROM deployment_targets WHERE id = ?", Long.class, target))
                .isZero();
    }

    private Long activeJob() {
        return jdbc.queryForObject("SELECT active_job_id FROM deployment_targets WHERE id = ?", Long.class,
                fixture.targetId());
    }

    private Long activeRelease() {
        return jdbc.queryForObject("SELECT active_release_id FROM deployment_targets WHERE id = ?", Long.class,
                fixture.targetId());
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
                VALUES (1, 'Lease root', '/tmp/apphub-target-lease-root', SHA2('/tmp/apphub-target-lease-root', 256), ?)
                """, requesterId());
    }

    /** One isolated project with an approved build/start version pair, a configuration and a target. */
    private Fixture newFixture(String tag) {
        String relativePath = "lease-" + tag + "-" + System.nanoTime();
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (1, ?, ?, SHA2(?, 256))
                """, "Lease " + tag, relativePath, relativePath);
        long projectId = jdbc.queryForObject("SELECT id FROM projects WHERE relative_path = ?", Long.class,
                relativePath);
        long buildVersionId = insertScriptVersion(projectId, "build-" + tag, "COMMAND");
        long startVersionId = insertScriptVersion(projectId, "start-" + tag, "SERVICE");
        long configVersionId = insertConfigVersion(projectId);
        jdbc.update("""
                INSERT INTO deployment_targets (project_id, environment, driver, build_script_version_id,
                    start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, version)
                VALUES (?, 'DEVELOPMENT', 'LOCAL_PROCESS', ?, ?, 'dist/app.bin', 8080, '/health', 30, 0)
                """, projectId, buildVersionId, startVersionId);
        long targetId = jdbc.queryForObject("SELECT id FROM deployment_targets WHERE project_id = ?", Long.class,
                projectId);
        return new Fixture(projectId, targetId, buildVersionId, startVersionId, configVersionId);
    }

    private long insertScriptVersion(long projectId, String name, String kind) {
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
                VALUES (?, ?, 1, '/bin/sh', '[]',
                    '{"type":"object","properties":{},"required":[],"additionalProperties":false}',
                    '.', ?, 'DEPLOY', 60, ?, 'k', ?, CURRENT_TIMESTAMP(6))
                """, projectId, scriptId, kind, "ab".repeat(32), requesterId());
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

    private long insertJob(Fixture fixture, String status) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, 1, ?, ?, ?, ?, 'DEPLOY', ?, '{}', ?, ?, ?, SHA2(?, 256), 'trace-lease',
                    CURRENT_TIMESTAMP(6))
                """, fixture.projectId(), fixture.targetId(), fixture.buildVersionId(), fixture.startVersionId(),
                fixture.configVersionId(), status, requesterId(), "project:" + fixture.projectId(),
                "lease-" + System.nanoTime(), status + System.nanoTime());
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private long insertRelease(Fixture fixture, String label) {
        jdbc.update("""
                INSERT INTO releases (project_id, target_id, version_label, source_revision, artifact_digest,
                    storage_key, build_script_version_id, start_script_version_id, config_version_id, verified,
                    created_at)
                VALUES (?, ?, ?, 'fixture-revision', ?, ?, ?, ?, ?, b'1', CURRENT_TIMESTAMP(6))
                """, fixture.projectId(), fixture.targetId(), label, "ab".repeat(32),
                fixture.projectId() + "/" + fixture.targetId() + "/" + label + "/lease.bin",
                fixture.buildVersionId(), fixture.startVersionId(), fixture.configVersionId());
        return jdbc.queryForObject("SELECT id FROM releases WHERE target_id = ? AND version_label = ?", Long.class,
                fixture.targetId(), label);
    }

    private long requesterId() {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
    }

    private record Fixture(long projectId, long targetId, long buildVersionId, long startVersionId,
                           long configVersionId) {
    }
}
