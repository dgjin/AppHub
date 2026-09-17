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

import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Recovery against real MySQL: expired leases freeze to UNKNOWN and never re-queue without a decision. */
@Testcontainers
class JobRecoveryServiceMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_recovery_test")
            .withUsername("apphub_recovery")
            .withPassword("isolated-recovery-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private JdbcTemplate jdbc;
    private JobLeaseService leases;
    private JobRecoveryService recovery;
    private long rootId;

    @BeforeEach
    void setUp() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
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
                VALUES (1, 'Recovery root', '/tmp/apphub-recovery-root', SHA2('/tmp/apphub-recovery-root', 256), ?)
                """, requesterId);
        rootId = 1L;
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('runner-lost', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                """);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        // A one-second lease makes expiry observable without waiting on wall-clock minutes.
        leases = new JobLeaseService(jdbc, transactions, Duration.ofSeconds(1), 3);
        recovery = new JobRecoveryService(jdbc);
    }

    @Test
    void anExpiredLeaseFreezesToUnknownAndIsNeverRequeuedAutomatically() throws Exception {
        insertQueuedJobs(2);
        // Only one job is leased, so the second stays available for the requeue check below.
        JobLeaseService.Claimed claimed = leases.claim("runner-lost", 1).getFirst();
        assertThat(jdbc.queryForObject("SELECT status FROM execution_jobs WHERE id = ?", String.class,
                claimed.jobId())).isEqualTo("RUNNING");

        assertThat(recovery.freezeExpiredLeases(10)).isEmpty();
        Thread.sleep(1_300);
        List<Long> frozen = recovery.freezeExpiredLeases(10);
        assertThat(frozen).containsExactly(claimed.jobId());

        assertThat(jdbc.queryForMap("""
                SELECT status, error_code, lease_owner, exit_code FROM execution_jobs WHERE id = ?
                """, claimed.jobId())).containsEntry("status", "UNKNOWN").containsEntry("error_code",
                "LEASE_EXPIRED").containsEntry("lease_owner", null).containsEntry("exit_code", null);
        // The frozen job is explicitly waiting for a human decision, not sitting in the queue again.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE status = 'QUEUED'",
                Long.class)).isEqualTo(1);
        assertThat(recovery.awaitingAdjudication(10)).extracting(JobRecoveryService.UnknownJob::jobId)
                .containsExactly(claimed.jobId());
        assertThat(recovery.awaitingAdjudication(10).getFirst().leaseGeneration())
                .isEqualTo(claimed.generation());
    }

    @Test
    void requeueRequiresAnExplicitDecisionOnTheReviewedGeneration() throws Exception {
        insertQueuedJobs(1);
        JobLeaseService.Claimed claimed = leases.claim("runner-lost", 1).getFirst();
        // A job that is still held cannot be put back in the queue.
        assertThat(recovery.requeueAfterAdjudication(claimed.jobId(), claimed.generation())).isFalse();
        Thread.sleep(1_300);
        recovery.freezeExpiredLeases(10);

        // A decision made against a different generation is refused.
        assertThat(recovery.requeueAfterAdjudication(claimed.jobId(), claimed.generation() + 5)).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM execution_jobs WHERE id = ?", String.class,
                claimed.jobId())).isEqualTo("UNKNOWN");

        assertThat(recovery.requeueAfterAdjudication(claimed.jobId(), claimed.generation())).isTrue();
        assertThat(jdbc.queryForMap("""
                SELECT status, error_code, started_at, finished_at FROM execution_jobs WHERE id = ?
                """, claimed.jobId())).containsEntry("status", "QUEUED")
                .containsEntry("error_code", "REQUEUED_BY_ADJUDICATION")
                .containsEntry("started_at", null).containsEntry("finished_at", null);
        // It can then be claimed again, with a higher generation than the reviewed one.
        JobLeaseService.Claimed reclaim = leases.claim("runner-lost", 1).getFirst();
        assertThat(reclaim.jobId()).isEqualTo(claimed.jobId());
        assertThat(reclaim.generation()).isEqualTo(claimed.generation() + 1);
    }

    private void insertQueuedJobs(int count) {
        long requester = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        for (int index = 0; index < count; index++) {
            jdbc.update("""
                    INSERT INTO execution_jobs (root_id, type, status, payload, requested_by, idempotency_scope,
                        idempotency_key, request_hash, trace_id, created_at)
                    VALUES (?, 'SCAN', 'QUEUED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-recovery', ?)
                    """, rootId, requester, "root:" + rootId, "job-" + index, "job-" + index,
                    Timestamp.from(base.plusSeconds(index)));
        }
    }
}
