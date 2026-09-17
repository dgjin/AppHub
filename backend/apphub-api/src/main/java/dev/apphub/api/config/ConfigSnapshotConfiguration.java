package dev.apphub.api.config;

import dev.apphub.core.config.ConfigSnapshotStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ConfigSnapshotConfiguration {
    /** The directory is validated on first use so an unconfigured deployment still boots and fails closed. */
    @Bean
    ConfigSnapshotStore configSnapshotStore(ConfigProperties properties) {
        return new ConfigSnapshotStore(properties.directory());
    }
}
