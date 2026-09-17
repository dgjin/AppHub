package dev.apphub.api.secret;

import dev.apphub.core.secret.SecretStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class SecretConfiguration {
    /** Configuration is validated on first use, so a deployment without a key still boots and fails closed. */
    @Bean
    SecretStore secretStore(SecretProperties properties) {
        return new SecretStore(properties.directory(), properties.masterKey());
    }
}
