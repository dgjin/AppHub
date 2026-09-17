package dev.apphub.core;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaMigratorTest {
    @Test
    void rejectsCleanRepairAndMissingActions() {
        for (String[] args : new String[][] {{}, {"clean"}, {"repair"}, {"migrate", "extra"}}) {
            var output = new ByteArrayOutputStream();
            try (var stream = new PrintStream(output, true, StandardCharsets.UTF_8)) {
                assertThat(SchemaMigrator.run(args, Map.of(), stream, stream)).isEqualTo(2);
            }
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("migrate|validate");
        }
    }

    @Test
    void missingMigrationCredentialsNeverFallBackToApiCredentials() {
        var output = new ByteArrayOutputStream();
        try (var stream = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            assertThat(SchemaMigrator.run(new String[] {"migrate"}, Map.of(
                    "APPHUB_DB_URL", "jdbc:mysql://127.0.0.1:33306/apphub",
                    "APPHUB_DB_USERNAME", "apphub_api", "APPHUB_DB_PASSWORD", "private-marker"),
                    stream, stream)).isEqualTo(1);
        }
        assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("Migration operation failed: IllegalArgumentException\n");
    }

    @Test
    void rejectsCredentialUrlsAndDriverOverridesWithoutPrintingValues() {
        for (String url : new String[] {"jdbc:h2:mem:private-marker",
                "jdbc:mysql://root:private-marker@127.0.0.1:33306/apphub",
                "jdbc:mysql://127.0.0.1:33306/apphub?password=private-marker",
                "jdbc:mysql://127.0.0.1:33306/apphub?socketFactory=private-marker",
                "jdbc:mysql://127.0.0.1:33306/apphub#private-marker"}) {
            var output = new ByteArrayOutputStream();
            try (var stream = new PrintStream(output, true, StandardCharsets.UTF_8)) {
                assertThat(SchemaMigrator.run(new String[] {"migrate"}, Map.of(
                        "APPHUB_MIGRATION_DB_URL", url, "APPHUB_MIGRATION_DB_USERNAME", "root",
                        "APPHUB_MIGRATION_DB_PASSWORD", "private-marker"), stream, stream)).isEqualTo(1);
            }
            assertThat(output.toString(StandardCharsets.UTF_8)).doesNotContain("private-marker", "jdbc:");
        }
    }
}
