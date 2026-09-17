package dev.apphub.api.operations;

import dev.apphub.api.execution.HealthProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The operational signals as Micrometer meters. Every meter reads the current export of the one
 * observation, so a scrape never measures on its own and every signal on it shares one reading; a
 * reading that has aged past the staleness window is NaN, which no alert rule can evaluate as healthy.
 */
@Configuration(proxyBeanMethods = false)
public class OperationsConfiguration {

    @Bean(destroyMethod = "close")
    OperationsSnapshotService operationsSnapshotService(JdbcTemplate jdbc, OperationsProperties operations,
            HealthProperties health) {
        return new OperationsSnapshotService(jdbc, operations, health, Clock.systemUTC());
    }

    @Bean
    MultiGauge operationsMetrics(OperationsSnapshotService snapshots, OperationsProperties operations,
            MeterRegistry registry) {
        MultiGauge runnerHeartbeats = MultiGauge.builder("apphub_runner_heartbeat_age_seconds")
                .description("Seconds since each registered runner last wrote a heartbeat; NaN when unknown.")
                .register(registry);
        // The rows are pushed by the observation itself: writing them from a value function would mutate
        // the registry while a scrape iterates it.
        snapshots.onRunnerHeartbeats((observedAt, ages) -> pushHeartbeats(runnerHeartbeats, ages));

        gauge(registry, snapshots, "apphub_jobs_queued", "Execution jobs waiting to be claimed.",
                OperationsSnapshotService.Export::queuedJobs);
        gauge(registry, snapshots, "apphub_jobs_oldest_queued_age_seconds",
                "Age of the oldest queued job in seconds.", OperationsSnapshotService.Export::oldestQueuedAgeSeconds);
        gauge(registry, snapshots, "apphub_jobs_expired_leases",
                "Running jobs whose lease has already expired.", OperationsSnapshotService.Export::expiredLeases);
        gauge(registry, snapshots, "apphub_jobs_frozen_unknown",
                "Jobs frozen in UNKNOWN.", OperationsSnapshotService.Export::frozenUnknownJobs);
        gauge(registry, snapshots, "apphub_runners_registered",
                "Runners registered as STARTING or RUNNING.", OperationsSnapshotService.Export::registeredRunners);
        gauge(registry, snapshots, "apphub_runner_max_heartbeat_age_seconds",
                "Age of the oldest registered runner heartbeat in seconds.",
                OperationsSnapshotService.Export::maxRunnerHeartbeatAgeSeconds);
        gauge(registry, snapshots, "apphub_service_instances_health_unknown",
                "Non-stopped instances whose health evidence is unknown or stale.",
                OperationsSnapshotService.Export::instancesWithUnknownHealth);
        gauge(registry, snapshots, "apphub_db_up",
                "Whether the latest observation reached the database.",
                OperationsSnapshotService.Export::databaseUp);
        gauge(registry, snapshots, "apphub_observation_age_seconds",
                "Age of the current observation in seconds.",
                OperationsSnapshotService.Export::observationAgeSeconds);
        gauge(registry, snapshots, "apphub_observation_fresh",
                "Whether the current observation is inside the staleness window.",
                OperationsSnapshotService.Export::fresh);
        gauge(registry, snapshots, "apphub_backup_present",
                "Whether the configured backup directory holds at least one backup.",
                OperationsSnapshotService.Export::backupPresent);
        gauge(registry, snapshots, "apphub_backup_age_seconds",
                "Age of the newest backup in seconds.", OperationsSnapshotService.Export::backupAgeSeconds);
        for (String path : operations.diskPaths()) {
            Gauge.builder("apphub_disk_used_ratio", snapshots,
                            service -> service.export().diskUsedRatios().getOrDefault(path, Double.NaN))
                    .description("Used fraction of the filesystem holding this path; NaN when unmeasurable.")
                    .tag("path", path)
                    .register(registry);
        }
        // One eager observation so the dynamic runner rows exist before the first scrape reads them.
        snapshots.export();
        return runnerHeartbeats;
    }

    private static void gauge(MeterRegistry registry, OperationsSnapshotService snapshots, String name,
            String description, ToDoubleFunction<OperationsSnapshotService.Export> reading) {
        Gauge.builder(name, snapshots, service -> reading.applyAsDouble(service.export()))
                .description(description)
                .register(registry);
    }

    private static void pushHeartbeats(MultiGauge gauge, Map<String, Double> ages) {
        List<MultiGauge.Row<?>> rows = new ArrayList<>(ages.size());
        ages.forEach((identity, ageSeconds) -> rows.add(MultiGauge.Row.of(Tags.of("identity", identity), ageSeconds)));
        gauge.register(rows, true);
    }
}
