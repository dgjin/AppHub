package dev.apphub.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Keeps this runner's {@code runner_instances} heartbeat fresh while the process is alive. The heartbeat is
 * the liveness signal the operations snapshot exports: the write uses the database clock, and the scheduler
 * beats independently of job execution, so a long build does not read as a dead runner.
 *
 * <p>Registration is fail-closed before any work is leased: a missing row means the operator skipped the
 * documented first-time step, and starting anyway would lease under an identity the foreign keys cannot
 * resolve. While running, a failed beat is logged loudly but never kills an in-flight pass; a missing row
 * detected later is the same configuration error and is logged as such on every interval.
 *
 * <p>A graceful stop marks the row {@code STOPPED} (best effort) so a stopped runner is not alerted as a
 * dead one; a hard kill leaves {@code RUNNING} with an ageing heartbeat, which is exactly the incident the
 * staleness alert covers.
 */
public final class RunnerHeartbeat {
    private static final Logger LOG = LoggerFactory.getLogger(RunnerHeartbeat.class);

    private final JdbcTemplate jdbc;
    private final RunnerProperties properties;
    private volatile ScheduledExecutorService scheduler;
    private volatile boolean started;

    public RunnerHeartbeat(JdbcTemplate jdbc, RunnerProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /**
     * The first beat, executed before any work is claimed. A zero-row update means the identity is not
     * registered; the caller must refuse to start.
     */
    public void requireRegistered() {
        String identity = requireIdentity();
        int updated = beat();
        if (updated != 1) {
            throw new IllegalStateException("Runner identity '" + identity + "' is not registered in"
                    + " runner_instances; register it first (see deploy/sql/runner-registration.sql.template).");
        }
    }

    /** Starts the periodic beat. Idempotent; the scheduler thread is a daemon and never outlives the JVM. */
    public void start() {
        if (started) {
            return;
        }
        int interval = properties.heartbeatIntervalSeconds();
        ThreadFactory daemon = runnable -> {
            Thread thread = new Thread(runnable, "runner-heartbeat");
            thread.setDaemon(true);
            return thread;
        };
        scheduler = Executors.newSingleThreadScheduledExecutor(daemon);
        scheduler.scheduleWithFixedDelay(this::beatQuietly, interval, interval, TimeUnit.SECONDS);
        started = true;
        LOG.info("Runner {} heartbeat every {}s.", properties.identity(), interval);
    }

    /** Stops the schedule and records a graceful stop. Best effort: shutdown must not fail on a write. */
    public void stop() {
        if (!started) {
            return;
        }
        started = false;
        ScheduledExecutorService running = scheduler;
        if (running != null) {
            running.shutdownNow();
        }
        try {
            jdbc.update("""
                    UPDATE runner_instances SET status = 'STOPPED'
                    WHERE identity_key = ? AND status IN ('STARTING', 'RUNNING')
                    """, properties.identity());
        } catch (RuntimeException failure) {
            LOG.error("Runner {} could not record its graceful stop.", properties.identity(), failure);
        }
    }

    /** One beat against the database clock; returns the affected row count (1 when registered). */
    public int beat() {
        return jdbc.update("""
                UPDATE runner_instances
                SET heartbeat_at = CURRENT_TIMESTAMP(6), status = 'RUNNING'
                WHERE identity_key = ?
                """, requireIdentity());
    }

    private void beatQuietly() {
        try {
            if (beat() != 1) {
                LOG.error("Runner {} is not registered in runner_instances; heartbeats update nothing."
                        + " Register the identity or stop this process.", properties.identity());
            }
        } catch (RuntimeException failure) {
            LOG.error("Runner {} heartbeat write failed; the liveness signal is stale until it recovers.",
                    properties.identity(), failure);
        }
    }

    private String requireIdentity() {
        if (properties.identity().isBlank()) {
            throw new IllegalStateException("apphub.runner.identity is required to heartbeat.");
        }
        return properties.identity();
    }
}
