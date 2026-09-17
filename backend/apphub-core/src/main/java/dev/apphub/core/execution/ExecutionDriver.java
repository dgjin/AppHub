package dev.apphub.core.execution;

import java.util.Optional;

/**
 * How a target would run its build and start steps, independent of the environment it belongs to.
 * Only LOCAL_PROCESS is implemented in this release; CONTAINER is a reserved enum value that every
 * entry point must refuse explicitly (ADR-07) instead of letting it look like a supported capability.
 */
public enum ExecutionDriver {
    LOCAL_PROCESS(true),
    CONTAINER(false);

    private final boolean supported;

    ExecutionDriver(boolean supported) {
        this.supported = supported;
    }

    public boolean supported() {
        return supported;
    }

    public static Optional<ExecutionDriver> fromApiValue(String value) {
        for (ExecutionDriver driver : values()) {
            if (driver.name().equals(value)) {
                return Optional.of(driver);
            }
        }
        return Optional.empty();
    }
}
