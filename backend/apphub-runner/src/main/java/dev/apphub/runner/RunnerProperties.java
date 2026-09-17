package dev.apphub.runner;

import dev.apphub.core.execution.JobLogStore;
import dev.apphub.core.release.ArtifactStore;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Runner identity, its own log/artifact directories, the confirmed P6-07 size budgets and the minimal
 * environment baseline every child starts from. Nothing here is inherited from the runner process itself.
 *
 * <p>The drive loop is opt-in: with {@code driveLoop} false the process reconciles once and exits, which
 * is the lifecycle the packaged-artifact verification expects. Production enables the loop explicitly so
 * the runner claims work continuously and refreshes its heartbeat while it is alive.
 */
@ConfigurationProperties(prefix = "apphub.runner")
public record RunnerProperties(String identity, Integer leaseTtlSeconds, Integer maxJobsPerPass,
                               String baselinePath, List<String> allowedEnvironmentNames, String logDirectory,
                               Long logMaxBytes, String artifactDirectory, Long artifactQuotaBytes,
                               Boolean driveLoop, Integer idleIntervalSeconds,
                               Integer heartbeatIntervalSeconds) {

    public RunnerProperties {
        identity = identity == null ? "" : identity.trim();
        leaseTtlSeconds = leaseTtlSeconds == null || leaseTtlSeconds < 5 ? 30 : leaseTtlSeconds;
        maxJobsPerPass = maxJobsPerPass == null || maxJobsPerPass < 1 ? 4 : maxJobsPerPass;
        baselinePath = baselinePath == null || baselinePath.isBlank() ? "/usr/bin:/bin" : baselinePath.trim();
        allowedEnvironmentNames = allowedEnvironmentNames == null ? List.of() : List.copyOf(allowedEnvironmentNames);
        logDirectory = logDirectory == null ? "" : logDirectory.trim();
        // A non-positive budget falls back to the confirmed default, never to unlimited.
        logMaxBytes = logMaxBytes == null || logMaxBytes < 1 ? JobLogStore.DEFAULT_MAX_BYTES : logMaxBytes;
        artifactDirectory = artifactDirectory == null ? "" : artifactDirectory.trim();
        artifactQuotaBytes = artifactQuotaBytes == null || artifactQuotaBytes < 1 ? ArtifactStore.DEFAULT_QUOTA_BYTES
                : artifactQuotaBytes;
        driveLoop = driveLoop != null && driveLoop;
        idleIntervalSeconds = idleIntervalSeconds == null || idleIntervalSeconds < 1 ? 5 : idleIntervalSeconds;
        heartbeatIntervalSeconds = heartbeatIntervalSeconds == null || heartbeatIntervalSeconds < 2 ? 10
                : heartbeatIntervalSeconds;
    }
}
