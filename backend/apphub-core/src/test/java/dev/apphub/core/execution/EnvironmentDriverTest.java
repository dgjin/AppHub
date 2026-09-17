package dev.apphub.core.execution;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The environment value space is decoupled from the driver, and the UI labels dev/staging/prod are a
 * display-only mapping: neither a display label can masquerade as an environment nor can a driver
 * value be accepted as one, and only LOCAL_PROCESS is a supported driver in this release.
 */
class EnvironmentDriverTest {
    @Test
    void environmentsMapToDisplayLabelsButOnlyTheApiValueTravelsTheWire() {
        assertThat(Environment.DEVELOPMENT.displayName()).isEqualTo("dev");
        assertThat(Environment.STAGING.displayName()).isEqualTo("staging");
        assertThat(Environment.PRODUCTION.displayName()).isEqualTo("prod");
        for (Environment environment : Environment.values()) {
            assertThat(environment.displayName()).isNotEqualTo(environment.name());
            assertThat(Environment.fromApiValue(environment.name())).contains(environment);
            // The display label is a UI concern: it is not an environment and never parsed as one.
            assertThat(Environment.fromApiValue(environment.displayName())).isEmpty();
            assertThat(Environment.fromApiValue(environment.name().toLowerCase())).isEmpty();
        }
        assertThat(Environment.fromApiValue("DEV")).isEmpty();
        assertThat(Environment.fromApiValue("PROD")).isEmpty();
        assertThat(Environment.fromApiValue(null)).isEmpty();
        assertThat(Environment.values()).containsExactly(Environment.DEVELOPMENT, Environment.STAGING,
                Environment.PRODUCTION);
    }

    @Test
    void theDriverIsIndependentOfTheEnvironmentAndOnlyLocalProcessIsSupported() {
        for (Environment environment : Environment.values()) {
            assertThat(ExecutionDriver.fromApiValue(environment.name())).isEmpty();
        }
        for (ExecutionDriver driver : ExecutionDriver.values()) {
            assertThat(Environment.fromApiValue(driver.name())).isEmpty();
        }
        assertThat(ExecutionDriver.LOCAL_PROCESS.supported()).isTrue();
        // CONTAINER stays visible as a reserved enum value, but it is not a supported capability.
        assertThat(ExecutionDriver.CONTAINER.supported()).isFalse();
        assertThat(ExecutionDriver.fromApiValue("CONTAINER")).contains(ExecutionDriver.CONTAINER);
        assertThat(ExecutionDriver.fromApiValue("LOCAL_PROCESS")).contains(ExecutionDriver.LOCAL_PROCESS);
        assertThat(ExecutionDriver.fromApiValue("DOCKER")).isEmpty();
        assertThat(ExecutionDriver.fromApiValue("local_process")).isEmpty();
        assertThat(ExecutionDriver.fromApiValue(null)).isEmpty();
    }
}
