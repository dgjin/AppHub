package dev.apphub.core.execution;

import java.util.Optional;

/**
 * Deployment environment as the API and the database see it. The UI labels dev/staging/prod are a
 * presentation detail of this enum (ADR-07): they are never accepted on the wire and never stored,
 * so a display abbreviation can never be mistaken for a real environment.
 */
public enum Environment {
    DEVELOPMENT("dev"),
    STAGING("staging"),
    PRODUCTION("prod");

    private final String displayName;

    Environment(String displayName) {
        this.displayName = displayName;
    }

    /** The label the interface shows; it is deliberately different from the wire value. */
    public String displayName() {
        return displayName;
    }

    /** Wire parsing accepts the API/DB value only: display labels such as "dev" are not environments. */
    public static Optional<Environment> fromApiValue(String value) {
        for (Environment environment : values()) {
            if (environment.name().equals(value)) {
                return Optional.of(environment);
            }
        }
        return Optional.empty();
    }
}
