package dev.apphub.runner;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** No JPA is on this classpath (see the pom exclusion), so core's entities are never scanned here. */
@SpringBootApplication
public class AppHubRunnerApplication {
    public static void main(String[] args) {
        SpringApplication.run(AppHubRunnerApplication.class, args);
    }
}
