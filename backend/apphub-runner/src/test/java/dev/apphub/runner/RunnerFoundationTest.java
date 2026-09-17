package dev.apphub.runner;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.ClassUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import javax.sql.DataSource;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(classes = AppHubRunnerApplication.class)
class RunnerFoundationTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_runner_test")
            .withUsername("root")
            .withPassword("isolated-migration-password")
            .withUrlParam("connectionTimeZone", "UTC");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) throws SQLException {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        try (var connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE USER 'apphub_runner'@'%' IDENTIFIED BY 'isolated-runner-password'");
            // Mirrors deploy/sql/grants.sql.template line for line: exactly the thirteen tables the
            // job loop and switchover touch. Migration bookkeeping and every other table stay
            // invisible, the same filtered-metadata reality the production runner account faces.
            statement.execute("GRANT SELECT, UPDATE ON apphub_runner_test.execution_jobs TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT, INSERT ON apphub_runner_test.releases TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT, INSERT, UPDATE ON apphub_runner_test.service_instances TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT, UPDATE ON apphub_runner_test.deployment_targets TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT, UPDATE ON apphub_runner_test.deployments TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT ON apphub_runner_test.script_versions TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT ON apphub_runner_test.project_scripts TO 'apphub_runner'@'%'");
            // The requester re-authorization reads and the project root lookup: SELECT-only, but
            // the deploy path refuses to run without them (a P6-06 drill finding).
            statement.execute("GRANT SELECT ON apphub_runner_test.app_users TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT ON apphub_runner_test.project_members TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT ON apphub_runner_test.project_member_capabilities TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT ON apphub_runner_test.projects TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT ON apphub_runner_test.project_roots TO 'apphub_runner'@'%'");
            statement.execute("GRANT SELECT, UPDATE ON apphub_runner_test.runner_instances TO 'apphub_runner'@'%'");
        }
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", () -> "apphub_runner");
        properties.add("spring.datasource.password", () -> "isolated-runner-password");
    }

    @Autowired DataSource dataSource;
    @Autowired Environment environment;
    @Autowired ApplicationContext context;

    @Test
    void startsWithoutWebServerOrMigrationPrivileges() throws SQLException {
        assertThat(environment.getProperty("spring.main.web-application-type")).isEqualTo("none");
        assertThat(environment.getProperty("spring.flyway.enabled")).isEqualTo("false");
        // No JPA/Hibernate on this classpath at all: a schema validator reflecting on the filtered
        // metadata of a least-privilege account is exactly the startup failure this test forbids.
        assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isNull();
        assertThat(ClassUtils.isPresent("org.springframework.orm.jpa.JpaTransactionManager", getClass().getClassLoader())).isFalse();
        assertThat(context.containsBean("entityManagerFactory")).isFalse();
        assertThat(context.getBeansOfType(Flyway.class)).isEmpty();
        assertThat(context.containsBean("userRepository")).isFalse();
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT CURRENT_USER()")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).startsWith("apphub_runner@");
        }
        // Migration bookkeeping is readable to root only; the applied count is verified out-of-band.
        try (var root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var statement = root.createStatement();
             var result = statement.executeQuery("SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getInt(1)).isEqualTo(6);
        }
    }

    @Test
    void databaseDeniesSchemaAndIdentityMutations() throws SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.execute("CREATE TABLE forbidden (id BIGINT)"))
                    .isInstanceOfSatisfying(SQLException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
            assertThatThrownBy(() -> statement.execute("UPDATE app_users SET enabled = 0"))
                    .isInstanceOfSatisfying(SQLException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
            assertThatThrownBy(() -> statement.execute("DELETE FROM audit_events"))
                    .isInstanceOfSatisfying(SQLException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
            assertThatThrownBy(() -> statement.execute("SELECT COUNT(*) FROM flyway_schema_history"))
                    .isInstanceOfSatisfying(SQLException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
            assertThatThrownBy(() -> statement.execute("SELECT COUNT(*) FROM secret_versions"))
                    .isInstanceOfSatisfying(SQLException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
        }
    }

    @Test
    void executionTimeRechecksRunUnderTheLeastPrivilegeAccount() throws SQLException {
        // The exact read shapes the deploy path (requesterStillAuthorized) and the command path
        // (projectDirectoryOf) issue at execution time: both must succeed on an empty schema,
        // which they only do when the grants above cover every joined table.
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            try (var result = statement.executeQuery("""
                    SELECT u.enabled, u.global_role, m.project_role, c.capability
                    FROM app_users u
                    LEFT JOIN project_members m ON m.project_id = 1 AND m.user_id = u.id
                    LEFT JOIN project_member_capabilities c ON c.member_id = m.id
                    WHERE u.id = 1
                    """)) {
                assertThat(result.next()).isFalse();
            }
            try (var result = statement.executeQuery("""
                    SELECT p.relative_path, r.canonical_path FROM projects p
                    JOIN project_roots r ON r.id = p.root_id WHERE p.id = 1
                    """)) {
                assertThat(result.next()).isFalse();
            }
        }
    }
}
