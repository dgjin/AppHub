package dev.apphub.core.execution;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * Reconciliation for work whose holder disappeared. An expired lease is frozen as UNKNOWN and never
 * re-queued automatically: a side effect may already have happened, so only an explicit human decision may
 * put the job back in the queue, and only once no holder remains.
 */
public final class JobRecoveryService {
    private final JdbcTemplate jdbc;

    public JobRecoveryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Freezes every job whose lease expired according to the database clock. The freeze is generation-guarded,
     * so a holder that came back and renewed in the meantime is not overwritten.
     */
    public List<Long> freezeExpiredLeases(int limit) {
        List<Long> expired = jdbc.queryForList("""
                SELECT id FROM execution_jobs
                WHERE status = 'RUNNING' AND lease_until IS NOT NULL AND lease_until < CURRENT_TIMESTAMP(6)
                ORDER BY lease_until, id
                LIMIT ?
                """, Long.class, limit);
        List<Long> frozen = new java.util.ArrayList<>();
        for (Long jobId : expired) {
            int updated = jdbc.update("""
                    UPDATE execution_jobs
                    SET status = 'UNKNOWN', error_code = 'LEASE_EXPIRED', finished_at = CURRENT_TIMESTAMP(6),
                        lease_owner = NULL, lease_until = NULL
                    WHERE id = ? AND status = 'RUNNING'
                      AND lease_until IS NOT NULL AND lease_until < CURRENT_TIMESTAMP(6)
                    """, jobId);
            if (updated == 1) {
                frozen.add(jobId);
            }
        }
        return frozen;
    }

    /** Jobs awaiting a human decision: their outcome is genuinely unknown, not failed and not retried. */
    public List<UnknownJob> awaitingAdjudication(int limit) {
        return jdbc.query("""
                SELECT id, project_id, type, error_code, lease_generation FROM execution_jobs
                WHERE status = 'UNKNOWN'
                ORDER BY created_at, id
                LIMIT ?
                """, (row, index) -> new UnknownJob(row.getLong("id"),
                        row.getObject("project_id") == null ? null : row.getLong("project_id"),
                        row.getString("type"), row.getString("error_code"), row.getLong("lease_generation")),
                limit);
    }

    /**
     * Puts a frozen job back in the queue on the strength of an explicit decision. It refuses while the job is
     * still held, is not UNKNOWN, or has a different generation than the one the operator reviewed.
     */
    public boolean requeueAfterAdjudication(long jobId, long reviewedGeneration) {
        return jdbc.update("""
                UPDATE execution_jobs
                SET status = 'QUEUED', error_code = 'REQUEUED_BY_ADJUDICATION', started_at = NULL,
                    finished_at = NULL, exit_code = NULL, cancel_requested = b'0'
                WHERE id = ? AND status = 'UNKNOWN' AND lease_owner IS NULL AND lease_until IS NULL
                  AND lease_generation = ?
                """, jobId, reviewedGeneration) == 1;
    }

    public record UnknownJob(long jobId, Long projectId, String type, String errorCode, long leaseGeneration) {
    }
}
