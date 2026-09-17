package dev.apphub.api.execution;

import dev.apphub.core.execution.JobLogStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class JobLogConfiguration {
    /** The directory is validated on first use, so an unconfigured deployment still boots and fails closed. */
    @Bean
    JobLogStore jobLogStore(LogProperties properties) {
        return new JobLogStore(properties.directory());
    }
}
