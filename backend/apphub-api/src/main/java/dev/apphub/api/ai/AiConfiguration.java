package dev.apphub.api.ai;

import java.time.Clock;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * AI explanation wiring: one quota limiter per dimension (user and project) plus the upstream client.
 * The provider key is only consulted by the client, which is only reachable from the server-side service.
 */
@Configuration(proxyBeanMethods = false)
public class AiConfiguration {
    private static final int MAX_QUOTA_ENTRIES = 10_000;

    @Bean
    AiQuotaLimiter aiUserQuotaLimiter(AiProperties properties) {
        return new AiQuotaLimiter(properties.userQuota().maxRequests(),
                Duration.ofSeconds(properties.userQuota().windowSeconds()), MAX_QUOTA_ENTRIES, Clock.systemUTC());
    }

    @Bean
    AiQuotaLimiter aiProjectQuotaLimiter(AiProperties properties) {
        return new AiQuotaLimiter(properties.projectQuota().maxRequests(),
                Duration.ofSeconds(properties.projectQuota().windowSeconds()), MAX_QUOTA_ENTRIES, Clock.systemUTC());
    }

    @Bean
    AiUpstreamClient aiUpstreamClient(AiProperties properties, ObjectMapper json) {
        return new AiUpstreamClient(properties, json);
    }
}
