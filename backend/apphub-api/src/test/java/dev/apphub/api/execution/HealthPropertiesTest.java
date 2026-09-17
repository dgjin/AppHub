package dev.apphub.api.execution;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The confirmed P6-07 budget: health evidence is fresh for 120 seconds, and no input removes the window. */
class HealthPropertiesTest {
    @Test
    void theConfirmedBudgetIsTheDefault() {
        assertThat(new HealthProperties(null).staleAfterSeconds()).isEqualTo(120);
    }

    @Test
    void aNonPositiveWindowFallsBackToTheBudgetNeverToUnlimited() {
        assertThat(new HealthProperties(0).staleAfterSeconds()).isEqualTo(120);
        assertThat(new HealthProperties(-5).staleAfterSeconds()).isEqualTo(120);
    }

    @Test
    void anExplicitWindowIsKept() {
        assertThat(new HealthProperties(60).staleAfterSeconds()).isEqualTo(60);
    }
}
