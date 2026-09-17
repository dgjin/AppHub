package dev.apphub.core;

import java.io.PrintStream;
import java.net.URI;
import java.util.Map;
import org.flywaydb.core.Flyway;

public final class SchemaMigrator {
    private SchemaMigrator() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    static int run(String[] args, Map<String, String> environment, PrintStream output, PrintStream error) {
        if (args.length != 1 || !(args[0].equals("migrate") || args[0].equals("validate"))) {
            error.println("Usage: SchemaMigrator migrate|validate");
            return 2;
        }
        try {
            String url = required(environment, "APPHUB_MIGRATION_DB_URL");
            String username = required(environment, "APPHUB_MIGRATION_DB_USERNAME");
            String password = required(environment, "APPHUB_MIGRATION_DB_PASSWORD");
            URI endpoint = URI.create(url.startsWith("jdbc:mysql://") ? url.substring(5) : "invalid:");
            if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getFragment() != null
                    || endpoint.getPath() == null || !endpoint.getPath().matches("/[A-Za-z0-9_]+")) {
                throw new IllegalArgumentException();
            }
            String query = endpoint.getRawQuery();
            if (query != null && !query.matches("connectionTimeZone=UTC(?:&forceConnectionTimeZoneToSession=true)?")) {
                throw new IllegalArgumentException();
            }
            // Flyway failure logs can include connection details; only emit the summaries below.
            Flyway flyway = Flyway.configure().dataSource(url, username, password).loggers(new String[0])
                    .cleanDisabled(true).baselineOnMigrate(false).validateOnMigrate(true).load();
            if (args[0].equals("migrate")) {
                var result = flyway.migrate();
                output.println("Migrations applied: " + result.migrationsExecuted);
            } else {
                flyway.validate();
                output.println("Migration validation passed.");
            }
            return 0;
        } catch (RuntimeException failure) {
            error.println("Migration operation failed: " + failure.getClass().getSimpleName());
            return 1;
        }
    }

    private static String required(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException();
        }
        return value;
    }
}
