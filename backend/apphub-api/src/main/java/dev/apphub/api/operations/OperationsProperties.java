package dev.apphub.api.operations;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Operations snapshot surface: how fresh a reading must be before it is presented as current, how often
 * the database batch is re-read, how long a scrape may wait for an in-flight refresh before it is answered
 * from the last observation, and the two filesystem signals (disk usage of the configured paths and the
 * age of the newest backup file). Everything here defaults to fail-safe values: unconfigured directories
 * report unknown instead of inventing a measurement, and a refresh that is outliving its wait window is
 * never presented as current. Instance health staleness reuses {@code apphub.health.stale-after-seconds},
 * the same rule the instance views present.
 */
@ConfigurationProperties(prefix = "apphub.operations")
public record OperationsProperties(Integer stalenessSeconds, Integer refreshSeconds, Integer refreshWaitSeconds,
                                   String backupDirectory, List<String> diskPaths) {

    public OperationsProperties {
        stalenessSeconds = stalenessSeconds == null || stalenessSeconds < 5 ? 60 : stalenessSeconds;
        refreshSeconds = refreshSeconds == null || refreshSeconds < 1 ? 5 : refreshSeconds;
        refreshWaitSeconds = refreshWaitSeconds == null || refreshWaitSeconds < 1 ? 5 : refreshWaitSeconds;
        backupDirectory = backupDirectory == null ? "" : backupDirectory.trim();
        diskPaths = diskPaths == null ? List.of() : List.copyOf(diskPaths);
    }
}
