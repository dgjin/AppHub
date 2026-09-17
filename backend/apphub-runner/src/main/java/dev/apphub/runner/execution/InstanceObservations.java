package dev.apphub.runner.execution;

import dev.apphub.core.execution.HealthProbe;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;

/**
 * The two observations a runner writes onto a service instance row, shared by the health check job and
 * the switchover so both record measurements exactly the same way: a probe result, and the loss of the
 * recorded process. Neither ever writes health it did not measure.
 */
final class InstanceObservations {

    private InstanceObservations() {
    }

    /** An instance whose recorded process no longer exists is DOWN/FAILED, never silently left looking healthy. */
    static void recordProcessLoss(JdbcTemplate jdbc, long instanceId, String errorCode) {
        Instant now = Instant.now();
        jdbc.update("""
                UPDATE service_instances
                SET health_status = 'DOWN', health_checked_at = ?, health_latency_ms = NULL, health_error_code = ?,
                    observed_at = ?, status = 'FAILED', version = version + 1
                WHERE id = ?
                """, Timestamp.from(now), errorCode, Timestamp.from(now), instanceId);
    }

    /** Stores one probe measurement; an UP answer also observes the service as running, never as stopping. */
    static void recordProbe(JdbcTemplate jdbc, long instanceId, HealthProbe.ProbeResult result) {
        jdbc.update("""
                UPDATE service_instances
                SET health_status = ?, health_checked_at = ?, health_latency_ms = ?, health_error_code = ?,
                    observed_at = ?, version = version + 1,
                    status = CASE WHEN ? = 'UP' AND status NOT IN ('STOPPING', 'STOPPED')
                                  THEN 'RUNNING' ELSE status END
                WHERE id = ?
                """, result.status(), Timestamp.from(result.checkedAt()), result.latencyMs(), result.errorCode(),
                Timestamp.from(Instant.now()), result.status(), instanceId);
    }
}
