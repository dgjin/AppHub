package dev.apphub.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class SchemaMigratorMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_cli_test")
            .withUsername("cli_test")
            .withPassword("isolated-cli-password")
            .withCommand("--default-time-zone=+00:00");

    @TempDir
    Path temporary;

    @Test
    void realCliMigratesAndValidatesWithoutStartingAnApplication() throws Exception {
        Map<String, String> environment = credentials("root", MYSQL.getPassword());
        Result first = cli(environment, "migrate");
        assertThat(first.exitCode()).isZero();
        assertThat(first.output()).isEqualTo("Migrations applied: 6\n");
        Result repeated = cli(environment, "migrate");
        assertThat(repeated.exitCode()).isZero();
        assertThat(repeated.output()).isEqualTo("Migrations applied: 0\n");
        Result validation = cli(environment, "validate");
        assertThat(validation.exitCode()).isZero();
        assertThat(validation.output()).isEqualTo("Migration validation passed.\n");
    }

    @Test
    void realDatabaseAuthenticationFailureDoesNotLogConnectionDataOrCredentials() throws Exception {
        Result failure = cli(credentials("private_marker_user", "private_marker_password"), "validate");
        assertThat(failure.exitCode()).isEqualTo(1);
        assertThat(failure.output()).matches("Migration operation failed: [A-Za-z]+\n")
                .doesNotContain("private_marker", MYSQL.getHost(), MYSQL.getDatabaseName(), "jdbc:", " at ");
    }

    @Test
    void realCliRejectsDestructiveCommandsAndApiCredentialFallback() throws Exception {
        Result destructive = cli(credentials("root", MYSQL.getPassword()), "clean");
        assertThat(destructive.exitCode()).isEqualTo(2);
        assertThat(destructive.output()).isEqualTo("Usage: SchemaMigrator migrate|validate\n");
        Result noMigrationCredentials = cli(Map.of("APPHUB_DB_URL", url(),
                "APPHUB_DB_USERNAME", "root", "APPHUB_DB_PASSWORD", MYSQL.getPassword()), "migrate");
        assertThat(noMigrationCredentials.exitCode()).isEqualTo(1);
        assertThat(noMigrationCredentials.output()).isEqualTo("Migration operation failed: IllegalArgumentException\n");
    }

    private Map<String, String> credentials(String username, String password) {
        return Map.of("APPHUB_MIGRATION_DB_URL", url(), "APPHUB_MIGRATION_DB_USERNAME", username,
                "APPHUB_MIGRATION_DB_PASSWORD", password);
    }

    private String url() {
        return "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306)
                + "/" + MYSQL.getDatabaseName() + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    }

    private Result cli(Map<String, String> environment, String... args) throws Exception {
        var command = new ArrayList<>(Arrays.asList(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path"), SchemaMigrator.class.getName()));
        command.addAll(Arrays.asList(args));
        var builder = new ProcessBuilder(command);
        builder.environment().keySet().removeIf(key -> key.startsWith("APPHUB_") || key.startsWith("FLYWAY_")
                || key.equals("JAVA_TOOL_OPTIONS") || key.equals("JDK_JAVA_OPTIONS") || key.equals("_JAVA_OPTIONS"));
        builder.environment().putAll(environment);
        Path log = temporary.resolve(UUID.randomUUID() + ".log");
        builder.redirectErrorStream(true).redirectOutput(log.toFile());
        Process process = builder.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("CLI must exit without a web server").isTrue();
            return new Result(process.exitValue(), Files.readString(log, StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private record Result(int exitCode, String output) {
    }
}
