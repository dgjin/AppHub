package dev.apphub.core.execution;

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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Leasing behaviour against real MySQL 8.4: exclusive claims, DB-clock leases, and generation-guarded writes. */
@Testcontainers
class JobLeaseServiceMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_lease_test")
            .withUsername("apphub_lease")
            .withPassword("isolated-lease-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private JobLeaseService leases;
    private long rootId;

    @BeforeEach
    void setUp() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc.update("DELETE FROM execution_jobs");
        jdbc.update("DELETE FROM projects");
        jdbc.update("DELETE FROM project_roots");
        jdbc.update("DELETE FROM runner_instances");
        jdbc.update("DELETE FROM audit_events");
        jdbc.update("DELETE FROM app_users");
        jdbc.update("""
                INSERT INTO app_users (username, password_hash, display_name, global_role, created_at)
                VALUES ('requester', 'hash', 'Requester', 'USER', CURRENT_TIMESTAMP(6))
                """);
        long requesterId = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        jdbc.update("""
                INSERT INTO project_roots (id, name, canonical_path, path_hash, created_by)
                VALUES (1, 'Lease root', '/tmp/apphub-lease-root', SHA2('/tmp/apphub-lease-root', 256), ?)
                """, requesterId);
        rootId = 1L;
        for (String identity : List.of("runner-a", "runner-b")) {
            jdbc.update("""
                    INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                    VALUES (?, 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                    """, identity);
        }
        leases = new JobLeaseService(jdbc,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), Duration.ofSeconds(30), 3);
    }

    @Test
    void twoRunnersNeverClaimTheSameJob() throws Exception {
        insertQueuedJobs(20);
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<List<JobLeaseService.Claimed>> first = () -> {
                start.await(10, TimeUnit.SECONDS);
                return leases.claim("runner-a", 20);
            };
            Callable<List<JobLeaseService.Claimed>> second = () -> {
                start.await(10, TimeUnit.SECONDS);
                return leases.claim("runner-b", 20);
            };
            var a = pool.submit(first);
            var b = pool.submit(second);
            Set<Long> claimedIds = java.util.stream.Stream.concat(
                            a.get(30, TimeUnit.SECONDS).stream(), b.get(30, TimeUnit.SECONDS).stream())
                    .map(JobLeaseService.Claimed::jobId).collect(Collectors.toSet());
            assertThat(claimedIds).hasSize(20);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE status = 'RUNNING'",
                    Long.class)).isEqualTo(20);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM execution_jobs WHERE status = 'QUEUED'
                    """, Long.class)).isZero();
            // Every job has exactly one owner and a strictly positive generation.
            assertThat(jdbc.queryForList("""
                    SELECT DISTINCT lease_owner FROM execution_jobs WHERE status = 'RUNNING'
                    """, String.class)).containsExactlyInAnyOrder("runner-a", "runner-b");
            assertThat(jdbc.queryForList("SELECT lease_generation FROM execution_jobs", Long.class))
                    .allMatch(generation -> generation == 1L);
            assertThat(leases.countHeldBy("runner-a") + leases.countHeldBy("runner-b")).isEqualTo(20);
        }
    }

    @Test
    void quotaLimitsOneClaimAndLeavesTheRestQueued() {
        insertQueuedJobs(20);
        List<JobLeaseService.Claimed> claimed = leases.claim("runner-a", 5);
        assertThat(claimed).hasSize(5);
        assertThat(claimed.stream().map(JobLeaseService.Claimed::jobId).collect(Collectors.toSet())).hasSize(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE status = 'QUEUED'", Long.class))
                .isEqualTo(15);
        // Claims follow the deterministic created_at, id order.
        assertThat(claimed.stream().map(JobLeaseService.Claimed::jobId).toList())
                .isSortedAccordingTo(java.util.Comparator.naturalOrder());
    }

    @Test
    void aStaleGenerationOrAnotherOwnerCannotWriteBack() {
        insertQueuedJobs(1);
        JobLeaseService.Claimed claimed = leases.claim("runner-a", 1).getFirst();

        assertThat(leases.finish(claimed.jobId(), "runner-a", claimed.generation() - 1, "SUCCEEDED", 0, null))
                .isFalse();
        assertThat(leases.renew(claimed.jobId(), "runner-b", claimed.generation())).isFalse();
        assertThat(leases.finish(claimed.jobId(), "runner-b", claimed.generation(), "SUCCEEDED", 0, null))
                .isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM execution_jobs WHERE id = ?", String.class,
                claimed.jobId())).isEqualTo("RUNNING");

        assertThat(leases.renew(claimed.jobId(), "runner-a", claimed.generation())).isTrue();
        assertThat(leases.finish(claimed.jobId(), "runner-a", claimed.generation(), "SUCCEEDED", 0, null)).isTrue();
        // The lease is released, so the same generation cannot be used twice.
        assertThat(leases.finish(claimed.jobId(), "runner-a", claimed.generation(), "SUCCEEDED", 0, null)).isFalse();
        assertThat(jdbc.queryForMap("SELECT status, lease_owner, lease_until FROM execution_jobs WHERE id = ?",
                claimed.jobId())).containsEntry("status", "SUCCEEDED").containsEntry("lease_owner", null);
    }

    @Test
    void freezingRecordsUnknownWithoutInventingAnOutcome() {
        insertQueuedJobs(1);
        JobLeaseService.Claimed claimed = leases.claim("runner-a", 1).getFirst();
        assertThat(leases.freeze(claimed.jobId(), "runner-a", claimed.generation(), "RUNNER_LOST")).isTrue();
        assertThat(jdbc.queryForMap("""
                SELECT status, exit_code, error_code FROM execution_jobs WHERE id = ?
                """, claimed.jobId())).containsEntry("status", "UNKNOWN").containsEntry("exit_code", null)
                .containsEntry("error_code", "RUNNER_LOST");
    }

    @Test
    void anExpiredLeaseIsVisibleByTheDatabaseClockOnly() throws Exception {
        JobLeaseService shortLeases = new JobLeaseService(jdbc,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), Duration.ofSeconds(1), 3);
        insertQueuedJobs(1);
        JobLeaseService.Claimed claimed = shortLeases.claim("runner-a", 1).getFirst();
        assertThat(shortLeases.expiredLeases(10)).isEmpty();
        Thread.sleep(1_300);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM execution_jobs
                WHERE id = ? AND lease_until < CURRENT_TIMESTAMP(6)
                """, Long.class, claimed.jobId())).isEqualTo(1);
        assertThat(shortLeases.expiredLeases(10)).containsExactly(claimed.jobId());
    }

    @Test
    void aClaimedJobIsNotLockedWhileItRuns() throws Exception {
        insertQueuedJobs(1);
        JobLeaseService.Claimed claimed = leases.claim("runner-a", 1).getFirst();
        // A separate connection takes the row immediately: the claim transaction is already committed, so no
        // long-running execution can hold a row lock or a database transaction open.
        try (Connection other = dataSource.getConnection(); Statement statement = other.createStatement()) {
            statement.execute("SET SESSION innodb_lock_wait_timeout = 1");
            try (ResultSet rows = statement.executeQuery(
                    "SELECT cancel_requested FROM execution_jobs WHERE id = " + claimed.jobId() + " FOR UPDATE")) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    @Test
    void claimSkipsRowsLockedByAnotherTransactionInsteadOfWaiting() throws Exception {
        insertQueuedJobs(3);
        long lockedId = jdbc.queryForObject("SELECT MIN(id) FROM execution_jobs", Long.class);
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.executeQuery("SELECT id FROM execution_jobs WHERE id = " + lockedId + " FOR UPDATE").next();
            }
            long started = System.nanoTime();
            List<JobLeaseService.Claimed> claimed = leases.claim("runner-a", 3);
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            assertThat(claimed).hasSize(2);
            assertThat(claimed.stream().map(JobLeaseService.Claimed::jobId))
                    .doesNotContain(lockedId);
            assertThat(elapsedMillis).isLessThan(2_000);
            holder.rollback();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM execution_jobs WHERE id = ?", String.class, lockedId))
                .isEqualTo("QUEUED");
    }

    private void insertQueuedJobs(int count) {
        long requester = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        for (int index = 0; index < count; index++) {
            jdbc.update("""
                    INSERT INTO execution_jobs (root_id, type, status, payload, requested_by, idempotency_scope,
                        idempotency_key, request_hash, trace_id, created_at)
                    VALUES (?, 'SCAN', 'QUEUED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-lease', ?)
                    """, rootId, requester, "root:" + rootId, "job-" + index, "job-" + index,
                    Timestamp.from(base.plusSeconds(index)));
        }
    }
}
