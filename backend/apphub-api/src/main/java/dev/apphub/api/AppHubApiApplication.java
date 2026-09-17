package dev.apphub.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@SpringBootApplication(scanBasePackages = {"dev.apphub.api", "dev.apphub.core"})
@EntityScan(basePackages = {"dev.apphub.api", "dev.apphub.core"})
@EnableJpaRepositories(basePackages = {"dev.apphub.api", "dev.apphub.core"})
@ConfigurationPropertiesScan(basePackages = {"dev.apphub.api", "dev.apphub.core"})
public class AppHubApiApplication {
    public static void main(String[] args) {
        SpringApplication.run(AppHubApiApplication.class, args);
    }
}
