package dev.apphub.core.execution;

import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Short-transaction job leasing. Claiming happens entirely inside one committed transaction using
 * {@code FOR UPDATE SKIP LOCKED}, so two runners never take the same job and the row lock is released long
 * before any child process runs. Time is always the database clock, never the caller's, and every write-back
 * is guarded by owner plus lease generation so a stale holder cannot overwrite a newer owner's result.
 */
public final class JobLeaseService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final long leaseTtlMicros;
    private final int maxDeadlockRetries;

    public JobLeaseService(JdbcTemplate jdbc, TransactionTemplate transactions, Duration leaseTtl,
                           int maxDeadlockRetries) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.leaseTtlMicros = leaseTtl.toNanos() / 1_000;
        this.maxDeadlockRetries = Math.max(0, maxDeadlockRetries);
    }

    /**
     * Claims up to {@code quota} queued jobs for one runner identity. The whole operation is one short
     * transaction; the returned jobs are already committed as RUNNING and have no lock held on them.
     */
    public List<Claimed> claim(String runnerIdentity, int quota) {
        if (quota < 1) {
            return List.of();
        }
        for (int attempt = 0; ; attempt++) {
            try {
                List<Claimed> claimed = transactions.execute(status -> claimOnce(runnerIdentity, quota));
                return claimed == null ? List.of() : claimed;
            } catch (DeadlockLoserDataAccessException deadlock) {
                // A bounded retry keeps a deadlock from being an unbounded stall or a lost lease.
                if (attempt >= maxDeadlockRetries) {
                    throw deadlock;
                }
            }
        }
    }

    private List<Claimed> claimOnce(String runnerIdentity, int quota) {
        List<Long> candidates = jdbc.queryForList("""
                SELECT id FROM execution_jobs
                WHERE status = 'QUEUED'
                ORDER BY created_at, id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """, Long.class, quota);
        List<Claimed> claimed = new ArrayList<>();
        for (Long jobId : candidates) {
            int claimedNow = jdbc.update("""
                    UPDATE execution_jobs
                    SET status = 'RUNNING', lease_owner = ?, lease_generation = lease_generation + 1,
                        lease_until = DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL ? MICROSECOND),
                        started_at = COALESCE(started_at, CURRENT_TIMESTAMP(6))
                    WHERE id = ? AND status = 'QUEUED'
                    """, runnerIdentity, leaseTtlMicros, jobId);
            if (claimedNow == 1) {
                claimed.add(jdbc.queryForObject("""
                        SELECT id, lease_generation, lease_until FROM execution_jobs WHERE id = ?
                        """, (row, index) -> new Claimed(row.getLong("id"), row.getLong("lease_generation"),
                        row.getTimestamp("lease_until").toInstant()), jobId));
            }
        }
        return claimed;
    }

    /** Extends the lease using the database clock; only the current owner and generation may renew. */
    public boolean renew(long jobId, String runnerIdentity, long generation) {
        return jdbc.update("""
                UPDATE execution_jobs
                SET lease_until = DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL ? MICROSECOND)
                WHERE id = ? AND lease_owner = ? AND lease_generation = ? AND status = 'RUNNING'
                """, leaseTtlMicros, jobId, runnerIdentity, generation) == 1;
    }

    /**
     * Writes a terminal outcome. A stale generation or a different owner updates nothing, so a superseded
     * holder cannot report a result for work that has been re-leased.
     */
    public boolean finish(long jobId, String runnerIdentity, long generation, String status, Integer exitCode,
                          String errorCode) {
        return jdbc.update("""
                UPDATE execution_jobs
                SET status = ?, exit_code = ?, error_code = ?, finished_at = CURRENT_TIMESTAMP(6),
                    lease_owner = NULL, lease_until = NULL
                WHERE id = ? AND lease_owner = ? AND lease_generation = ? AND status = 'RUNNING'
                """, status, exitCode, errorCode, jobId, runnerIdentity, generation) == 1;
    }

    /**
     * Releases a lease without claiming an outcome. UNKNOWN is deliberately not a success and not a failure:
     * a caller must never re-run side effects on the strength of it.
     */
    public boolean freeze(long jobId, String runnerIdentity, long generation, String errorCode) {
        return jdbc.update("""
                UPDATE execution_jobs
                SET status = 'UNKNOWN', error_code = ?, finished_at = CURRENT_TIMESTAMP(6),
                    lease_owner = NULL, lease_until = NULL
                WHERE id = ? AND lease_owner = ? AND lease_generation = ? AND status = 'RUNNING'
                """, errorCode, jobId, runnerIdentity, generation) == 1;
    }

    /** Jobs whose lease already expired, according to the database clock. */
    public List<Long> expiredLeases(int limit) {
        return jdbc.queryForList("""
                SELECT id FROM execution_jobs
                WHERE status = 'RUNNING' AND lease_until IS NOT NULL AND lease_until < CURRENT_TIMESTAMP(6)
                ORDER BY lease_until, id
                LIMIT ?
                """, Long.class, limit);
    }

    public long countHeldBy(String runnerIdentity) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM execution_jobs WHERE status = 'RUNNING' AND lease_owner = ?
                """, Long.class, runnerIdentity);
        return count == null ? 0 : count;
    }

    public record Claimed(long jobId, long generation, java.time.Instant leaseUntil) {
    }
}
