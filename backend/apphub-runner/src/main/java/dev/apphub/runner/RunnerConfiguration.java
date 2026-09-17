package dev.apphub.runner;

import dev.apphub.core.execution.HealthProbe;
import dev.apphub.core.execution.JobLeaseService;
import dev.apphub.core.execution.JobLogStore;
import dev.apphub.core.execution.JobRecoveryService;
import dev.apphub.core.release.ArtifactStore;
import dev.apphub.core.release.TargetLeaseService;
import dev.apphub.runner.execution.ProcessLauncher;
import dev.apphub.runner.execution.ProcessRunner;
import dev.apphub.runner.execution.RunnerJobLoop;
import dev.apphub.runner.execution.ServiceLauncher;
import dev.apphub.runner.execution.ServiceSwitchover;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.time.Duration;

/**
 * Wires only what a runner needs: raw JDBC plus the core lease/log/recovery primitives. No repositories, no
 * web layer and no account management are created here, so a runner process cannot administer users or
 * migrate the schema even by accident.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RunnerProperties.class)
public class RunnerConfiguration {
    @Bean
    JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean
    PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    TransactionTemplate transactionTemplate(PlatformTransactionManager transactions) {
        return new TransactionTemplate(transactions);
    }

    @Bean
    ObjectMapper objectMapper() {
        return new ObjectMapper();
    }

    @Bean
    JobLogStore jobLogStore(RunnerProperties properties) {
        return new JobLogStore(properties.logDirectory(), properties.logMaxBytes());
    }

    @Bean
    ArtifactStore artifactStore(RunnerProperties properties) {
        return new ArtifactStore(properties.artifactDirectory(), properties.artifactQuotaBytes());
    }

    @Bean
    JobLeaseService jobLeaseService(JdbcTemplate jdbc, TransactionTemplate transactions, RunnerProperties properties) {
        return new JobLeaseService(jdbc, transactions, Duration.ofSeconds(properties.leaseTtlSeconds()), 3);
    }

    @Bean
    JobRecoveryService jobRecoveryService(JdbcTemplate jdbc) {
        return new JobRecoveryService(jdbc);
    }

    @Bean
    RunnerHeartbeat runnerHeartbeat(JdbcTemplate jdbc, RunnerProperties properties) {
        return new RunnerHeartbeat(jdbc, properties);
    }

    @Bean
    TargetLeaseService targetLeaseService(JdbcTemplate jdbc) {
        return new TargetLeaseService(jdbc);
    }

    @Bean
    ProcessRunner processRunner() {
        return new ProcessRunner();
    }

    @Bean
    HealthProbe healthProbe() {
        return new HealthProbe();
    }

    @Bean
    ServiceLauncher serviceLauncher() {
        return new ServiceLauncher();
    }

    @Bean
    ServiceSwitchover serviceSwitchover(JdbcTemplate jdbc, JobLogStore logs, ServiceLauncher launcher,
                                        HealthProbe probes, TargetLeaseService targetLeases, ObjectMapper json) {
        return new ServiceSwitchover(jdbc, logs, launcher, probes, targetLeases, json);
    }

    @Bean
    RunnerJobLoop runnerJobLoop(JdbcTemplate jdbc, JobLeaseService leases, JobRecoveryService recovery,
                                JobLogStore logs, ProcessLauncher processes, ObjectMapper json,
                                RunnerProperties properties, ArtifactStore artifacts,
                                TargetLeaseService targetLeases, HealthProbe healthProbe,
                                ServiceSwitchover switchover) {
        return new RunnerJobLoop(jdbc, leases, recovery, logs, processes, json, properties, artifacts, targetLeases,
                healthProbe, switchover);
    }
}
