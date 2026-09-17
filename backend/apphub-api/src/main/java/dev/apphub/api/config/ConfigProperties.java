package dev.apphub.api.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Controlled directory holding configuration snapshots. Empty denies every configuration operation, so an
 * unconfigured deployment cannot accept a snapshot it has nowhere safe to put.
 */
@ConfigurationProperties(prefix = "apphub.configs")
public record ConfigProperties(String directory) {

    public ConfigProperties {
        directory = directory == null ? "" : directory.trim();
    }
}
