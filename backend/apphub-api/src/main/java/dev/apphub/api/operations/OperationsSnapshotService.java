package dev.apphub.api.operations;

import dev.apphub.api.execution.HealthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

/**
 * The single observation behind the operational signals. One short read-heavy batch per refresh gathers
 * queue depth, lost leases, frozen work, runner heartbeats and instance health; disk usage and backup age
 * are measured alongside it. Readings carry the instant they were observed and go unknown - NaN plus a
 * freshness of zero - once they are older than {@code apphub.operations.staleness-seconds}; the age gauge
 * keeps counting so an expired reading is visible as expired, never presented as current.
 *
 * <p>A failed database read never invents values: the last successful observation stays in place (and
 * ages out by the same rule), while {@code apphub_db_up} reports the truth of the latest attempt. An
 * unconfigured backup directory or disk path reports unknown rather than zero, because "not measured"
 * and "measured as healthy" must never read the same.
 *
 * <p>Refreshes run on one background thread and a scrape waits at most
 * {@code apphub.operations.refresh-wait-seconds} for the in-flight one - the window belongs to the
 * attempt, so the many meter readings of one scrape share its remaining window instead of stacking
 * one window each. A database that is slow to refuse (a connection attempt burning its whole pool
 * timeout) must never stall the metrics endpoint itself past Prometheus's scrape timeout, or the
 * signals that describe the outage would be the ones lost to it. A wait that does not see the
 * attempt finish answers from the last observation under the usual aging rule; the next export
 * presents the completed attempt.
 */
public final class OperationsSnapshotService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OperationsSnapshotService.class);

    private final JdbcTemplate jdbc;
    private final OperationsProperties operations;
    private final HealthProperties health;
    private final Clock clock;
    private final ExecutorService refresher = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "operations-snapshot-refresh");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private volatile Future<?> refreshTask;
    private volatile long refreshStartedNanos;
    private volatile Snapshot snapshot = Snapshot.initial();
    private volatile BiConsumer<Instant, Map<String, Double>> runnerHeartbeatSink = (at, ages) -> {
    };

    public OperationsSnapshotService(JdbcTemplate jdbc, OperationsProperties operations, HealthProperties health,
                                     Clock clock) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.health = health;
        this.clock = clock;
    }

    /**
     * Receives every refreshed per-runner heartbeat reading, so the dynamic gauge rows always mirror the
     * latest observation instead of being rebuilt while a scrape iterates the registry.
     */
    public void onRunnerHeartbeats(BiConsumer<Instant, Map<String, Double>> sink) {
        this.runnerHeartbeatSink = sink;
    }

    /** The current export, refreshing the observation when it is older than the refresh interval. */
    public Export export() {
        Snapshot current = snapshot;
        if (current.lastAttemptAt == null
                || Duration.between(current.lastAttemptAt, clock.instant()).getSeconds() >= operations.refreshSeconds()) {
            current = refreshWithinWaitWindow();
        }
        return current.toExport(clock.instant(), operations.stalenessSeconds());
    }

    /**
     * Starts a refresh when none is in flight and waits at most the configured window for whichever one
     * is. The window belongs to the attempt itself: the many meter readings of one scrape share the
     * same remaining window instead of each waiting a fresh one, so no scrape can stack N windows and
     * outlive the scrape timeout the bound exists to protect. Waiting callers never queue: once the
     * window passes, the last observation answers, and the completed attempt - failure included - is
     * presented by the next export. The triggering request's MDC (the traceId) travels to the background
     * thread so a failing read stays attributable to its scrape.
     */
    private Snapshot refreshWithinWaitWindow() {
        if (refreshing.compareAndSet(false, true)) {
            refreshStartedNanos = System.nanoTime();
            Map<String, String> context = MDC.getCopyOfContextMap();
            refreshTask = refresher.submit(() -> {
                if (context != null) {
                    MDC.setContextMap(context);
                }
                try {
                    refresh();
                } finally {
                    MDC.clear();
                    refreshing.set(false);
                }
            });
        }
        Future<?> pending = refreshTask;
        if (pending != null) {
            long remainingNanos = TimeUnit.SECONDS.toNanos(operations.refreshWaitSeconds())
                    - (System.nanoTime() - refreshStartedNanos);
            if (remainingNanos > 0) {
                try {
                    pending.get(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (TimeoutException stillRunning) {
                    // The attempt is not done; the current snapshot keeps its aging semantics.
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException failure) {
                    LOG.warn("Operations snapshot: the refresh task failed outside the read itself.",
                            failure.getCause());
                }
            }
        }
        return snapshot;
    }

    @Override
    public void close() {
        refresher.shutdownNow();
    }

    private synchronized Snapshot refresh() {
        Snapshot previous = snapshot;
        Instant observedAt = previous.observedAt;
        DatabaseReadings readings = previous.readings;
        boolean databaseReached;
        try {
            readings = readDatabase();
            observedAt = clock.instant();
            databaseReached = true;
        } catch (RuntimeException failure) {
            // Every JDBC failure surfaces as a DataAccessException, itself a RuntimeException; one catch
            // keeps the last successful reading in place and lets it age out under the staleness rule.
            databaseReached = false;
            if (previous.lastAttemptAt != null && previous.databaseReached) {
                LOG.warn("Operations snapshot: the database read failed; readings stay at their last"
                        + " successful observation and go unknown when stale.", failure);
            }
        }
        if (databaseReached && previous.lastAttemptAt != null && !previous.databaseReached) {
            LOG.info("Operations snapshot: the database read recovered.");
        }
        Map<String, Double> diskRatios = readDiskRatios(previous.diskRatios);
        BackupObservation backup = readBackup(previous);
        Snapshot next = new Snapshot(clock.instant(), readings, observedAt, databaseReached, diskRatios,
                backup.present(), backup.ageSeconds());
        snapshot = next;
        if (readings != null && observedAt != null) {
            runnerHeartbeatSink.accept(observedAt, freshnessAdjusted(readings.runnerHeartbeatAgeSeconds(),
                    next.freshAt(clock.instant(), operations.stalenessSeconds())));
        }
        return next;
    }

    private DatabaseReadings readDatabase() {
        DatabaseReadings readings = jdbc.queryForObject("""
                SELECT
                  (SELECT COUNT(*) FROM execution_jobs WHERE status = 'QUEUED') AS queued_jobs,
                  (SELECT COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at), CURRENT_TIMESTAMP(6)), 0)
                     FROM execution_jobs WHERE status = 'QUEUED') AS oldest_queued_age_seconds,
                  (SELECT COUNT(*) FROM execution_jobs
                     WHERE status = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP(6)) AS expired_leases,
                  (SELECT COUNT(*) FROM execution_jobs WHERE status = 'UNKNOWN') AS frozen_unknown_jobs,
                  (SELECT COUNT(*) FROM runner_instances
                     WHERE status IN ('STARTING', 'RUNNING')) AS registered_runners,
                  (SELECT COUNT(*) FROM service_instances
                     WHERE status <> 'STOPPED'
                       AND (health_status = 'UNKNOWN' OR health_checked_at IS NULL
                            OR health_checked_at < DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL ? SECOND)))
                     AS instances_health_unknown
                """, (rs, rowNum) -> new DatabaseReadings(rs.getLong("queued_jobs"),
                rs.getLong("oldest_queued_age_seconds"), rs.getLong("expired_leases"),
                rs.getLong("frozen_unknown_jobs"), rs.getLong("registered_runners"),
                rs.getLong("instances_health_unknown")), health.staleAfterSeconds());
        Map<String, Long> heartbeatAges = new LinkedHashMap<>();
        jdbc.query("""
                SELECT identity_key, GREATEST(TIMESTAMPDIFF(SECOND, heartbeat_at, CURRENT_TIMESTAMP(6)), 0)
                    AS age_seconds
                FROM runner_instances WHERE status IN ('STARTING', 'RUNNING') ORDER BY identity_key
                """, rs -> {
            heartbeatAges.put(rs.getString("identity_key"), rs.getLong("age_seconds"));
        });
        return readings.withRunnerHeartbeatAgeSeconds(heartbeatAges);
    }

    /** Measures every configured path; a path that cannot be measured reports NaN, never a made-up value. */
    private Map<String, Double> readDiskRatios(Map<String, Double> previous) {
        Map<String, Double> ratios = new LinkedHashMap<>();
        for (String configured : operations.diskPaths()) {
            Double ratio = null;
            try {
                FileStore store = Files.getFileStore(Path.of(configured));
                long total = store.getTotalSpace();
                ratio = total <= 0 ? Double.NaN : 1.0 - (double) store.getUsableSpace() / total;
            } catch (IOException | RuntimeException failure) {
                ratio = Double.NaN;
                if (!Double.isNaN(previousGet(previous, configured))) {
                    LOG.warn("Operations snapshot: disk usage for {} cannot be measured; reporting unknown.",
                            configured, failure);
                }
            }
            ratios.put(configured, ratio);
        }
        return ratios;
    }

    private BackupObservation readBackup(Snapshot previous) {
        String directory = operations.backupDirectory();
        if (directory.isBlank()) {
            return new BackupObservation(Double.NaN, Double.NaN);
        }
        Path root = Path.of(directory);
        Instant newest = null;
        if (Files.isDirectory(root)) {
            try (Stream<Path> stream = Files.walk(root, 2)) {
                for (Path file : stream.limit(10_000).filter(Files::isRegularFile).toList()) {
                    Instant modified = Files.getLastModifiedTime(file).toInstant();
                    if (newest == null || modified.isAfter(newest)) {
                        newest = modified;
                    }
                }
            } catch (IOException | RuntimeException failure) {
                if (!Double.isNaN(previous.backupPresent())) {
                    LOG.warn("Operations snapshot: backup directory {} cannot be scanned; reporting unknown.",
                            directory, failure);
                }
                return new BackupObservation(Double.NaN, Double.NaN);
            }
        }
        if (newest == null) {
            // Configured but holding no backup yet: present=0 is the truth, and the alert covers it.
            return new BackupObservation(0, Double.NaN);
        }
        return new BackupObservation(1, (double) Duration.between(newest, clock.instant()).getSeconds());
    }

    private static Map<String, Double> freshnessAdjusted(Map<String, Long> ages, boolean fresh) {
        Map<String, Double> adjusted = new LinkedHashMap<>();
        for (Map.Entry<String, Long> entry : ages.entrySet()) {
            adjusted.put(entry.getKey(), fresh ? (double) entry.getValue() : Double.NaN);
        }
        return adjusted;
    }

    private static double previousGet(Map<String, Double> previous, String key) {
        Double value = previous.get(key);
        return value == null ? Double.NaN : value;
    }

    /** Every exported value for one scrape; NaN means unknown, never zero. */
    public record Export(Instant observedAt, double observationAgeSeconds, double fresh, double databaseUp,
                         double queuedJobs, double oldestQueuedAgeSeconds, double expiredLeases,
                         double frozenUnknownJobs, double registeredRunners, double maxRunnerHeartbeatAgeSeconds,
                         Map<String, Double> runnerHeartbeatAgeSeconds, double instancesWithUnknownHealth,
                         Map<String, Double> diskUsedRatios, double backupPresent, double backupAgeSeconds) {
    }

    private record DatabaseReadings(long queuedJobs, long oldestQueuedAgeSeconds, long expiredLeases,
                                    long frozenUnknownJobs, long registeredRunners,
                                    long instancesWithUnknownHealth, Map<String, Long> runnerHeartbeatAgeSeconds) {

        DatabaseReadings(long queuedJobs, long oldestQueuedAgeSeconds, long expiredLeases, long frozenUnknownJobs,
                         long registeredRunners, long instancesWithUnknownHealth) {
            this(queuedJobs, oldestQueuedAgeSeconds, expiredLeases, frozenUnknownJobs, registeredRunners,
                    instancesWithUnknownHealth, Map.of());
        }

        DatabaseReadings withRunnerHeartbeatAgeSeconds(Map<String, Long> ages) {
            return new DatabaseReadings(queuedJobs, oldestQueuedAgeSeconds, expiredLeases, frozenUnknownJobs,
                    registeredRunners, instancesWithUnknownHealth, Map.copyOf(ages));
        }

        long maxRunnerHeartbeatAgeSeconds() {
            return runnerHeartbeatAgeSeconds.values().stream().mapToLong(Long::longValue).max().orElse(0);
        }
    }

    private record BackupObservation(double present, double ageSeconds) {
    }

    private record Snapshot(Instant lastAttemptAt, DatabaseReadings readings, Instant observedAt,
                            boolean databaseReached, Map<String, Double> diskRatios, double backupPresent,
                            double backupAgeSeconds) {

        static Snapshot initial() {
            return new Snapshot(null, null, null, false, Map.of(), Double.NaN, Double.NaN);
        }

        boolean freshAt(Instant now, int stalenessSeconds) {
            return observedAt != null && Duration.between(observedAt, now).getSeconds() <= stalenessSeconds;
        }

        Export toExport(Instant now, int stalenessSeconds) {
            boolean fresh = freshAt(now, stalenessSeconds);
            boolean usable = fresh && readings != null;
            double age = observedAt == null ? Double.NaN : Duration.between(observedAt, now).getSeconds();
            Map<String, Double> heartbeatAges = new LinkedHashMap<>();
            if (usable) {
                readings.runnerHeartbeatAgeSeconds()
                        .forEach((identity, heartbeatAge) -> heartbeatAges.put(identity, (double) heartbeatAge));
            } else if (readings != null) {
                readings.runnerHeartbeatAgeSeconds().forEach((identity, ignored) -> heartbeatAges.put(identity, Double.NaN));
            }
            return new Export(observedAt, age, fresh ? 1 : 0, databaseReached ? 1 : 0,
                    unknownWhen(!usable, readings == null ? 0 : readings.queuedJobs()),
                    unknownWhen(!usable, readings == null ? 0 : readings.oldestQueuedAgeSeconds()),
                    unknownWhen(!usable, readings == null ? 0 : readings.expiredLeases()),
                    unknownWhen(!usable, readings == null ? 0 : readings.frozenUnknownJobs()),
                    unknownWhen(!usable, readings == null ? 0 : readings.registeredRunners()),
                    unknownWhen(!usable, readings == null ? 0 : readings.maxRunnerHeartbeatAgeSeconds()),
                    Map.copyOf(heartbeatAges),
                    unknownWhen(!usable, readings == null ? 0 : readings.instancesWithUnknownHealth()),
                    Map.copyOf(diskRatios), backupPresent, backupAgeSeconds);
        }

        private static double unknownWhen(boolean unknown, long value) {
            return unknown ? Double.NaN : value;
        }
    }
}
