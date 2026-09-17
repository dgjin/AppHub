package dev.apphub.api.cleanup;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** How long a frozen cleanup inventory stays confirmable, and how deep the cache inventory walks. */
@ConfigurationProperties(prefix = "apphub.cleanup")
public record CleanupProperties(Integer planTtlSeconds, Integer maxScanDepth, Integer maxItems) {

    public CleanupProperties {
        planTtlSeconds = planTtlSeconds == null || planTtlSeconds < 1 ? 1_800 : planTtlSeconds;
        maxScanDepth = maxScanDepth == null || maxScanDepth < 1 ? 4 : maxScanDepth;
        maxItems = maxItems == null || maxItems < 1 ? 1_000 : maxItems;
    }
}
