package dev.apphub.api.execution;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Health observation freshness: the confirmed P6-07 budget is 120 seconds. A stored probe result older
 * than this window is presented as UNKNOWN: the contract only lets real measurement say UP/DOWN, so
 * stale evidence must not keep claiming either.
 */
@ConfigurationProperties(prefix = "apphub.health")
public record HealthProperties(Integer staleAfterSeconds) {

    public HealthProperties {
        staleAfterSeconds = staleAfterSeconds == null || staleAfterSeconds < 1 ? 120 : staleAfterSeconds;
    }
}
