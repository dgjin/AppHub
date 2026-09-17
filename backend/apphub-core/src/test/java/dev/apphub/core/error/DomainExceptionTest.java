package dev.apphub.core.error;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DomainExceptionTest {
    @Test
    void exposesTheStatusCodeAndSafeMessageForProblemDetails() {
        DomainException error = new DomainException(409, "LAST_ADMIN", "The last administrator cannot be disabled");

        assertThat(error).isInstanceOf(RuntimeException.class);
        assertThat(error.getStatus()).isEqualTo(409);
        assertThat(error.getCode()).isEqualTo("LAST_ADMIN");
        assertThat(error.getMessage()).isEqualTo("The last administrator cannot be disabled");
    }
}
