package dev.apphub.core.release;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Target execution lease and active-release pointer CAS, both as single conditional statements. The lease
 * serializes deploys of one target: it is acquired before any execution state changes and released only
 * after a confirmed terminal write-back, so a target whose stop could not be confirmed stays frozen under
 * its holder instead of being taken over concurrently. The pointer switch is NULL-safe and guarded by the
 * caller's expected previous release, so a stale confirmation writes nothing. Neither statement bumps the
 * aggregate version: operational pointers and the client-facing CAS token are deliberately separate.
 */
public final class TargetLeaseService {
    private final JdbcTemplate jdbc;

    public TargetLeaseService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Acquires the target's execution lease for one job in a single conditional UPDATE, so two runners can
     * never both hold it. A job that already holds the lease may re-acquire it, which lets a job requeued by
     * an explicit adjudication take its own lease back after recovery froze it.
     */
    public boolean acquire(long projectId, long targetId, long jobId) {
        return jdbc.update("""
                UPDATE deployment_targets
                SET active_job_id = ?
                WHERE project_id = ? AND id = ?
                  AND (active_job_id IS NULL OR active_job_id = ?)
                """, jobId, projectId, targetId, jobId) == 1;
    }

    /** Releases the lease only while this job still holds it; a superseded holder releases nothing. */
    public boolean release(long projectId, long targetId, long jobId) {
        return jdbc.update("""
                UPDATE deployment_targets
                SET active_job_id = NULL
                WHERE project_id = ? AND id = ? AND active_job_id = ?
                """, projectId, targetId, jobId) == 1;
    }

    /**
     * NULL-safe CAS on the single active pointer: writes only when the stored value still equals the one the
     * caller verified ({@code null} meaning "no active release yet"), so a stale confirmation changes nothing.
     */
    public boolean switchActiveRelease(long projectId, long targetId, Long expectedReleaseId, long newReleaseId) {
        return jdbc.update("""
                UPDATE deployment_targets
                SET active_release_id = ?
                WHERE project_id = ? AND id = ? AND active_release_id <=> ?
                """, newReleaseId, projectId, targetId, expectedReleaseId) == 1;
    }

    /**
     * Releases leases whose holder already recorded a confirmed terminal outcome. Only the crash window
     * between that write-back and the release leaves such a lease behind, and without this recovery the
     * target would stay frozen forever. UNKNOWN, RUNNING and QUEUED holders keep their lease: an unconfirmed
     * outcome must never be followed by a concurrent takeover.
     */
    public int releaseTerminalLeases() {
        return jdbc.update("""
                UPDATE deployment_targets t
                JOIN execution_jobs j ON j.id = t.active_job_id
                SET t.active_job_id = NULL
                WHERE j.status IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
                """);
    }
}
