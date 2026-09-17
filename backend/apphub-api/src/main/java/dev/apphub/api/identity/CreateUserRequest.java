package dev.apphub.api.identity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import dev.apphub.api.security.PasswordPolicy;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateUserRequest(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}") String username,
        @NotBlank @Size(max = 72) String password,
        @NotBlank @Size(max = 100) String displayName,
        @NotBlank @Pattern(regexp = "ADMIN|USER") String globalRole) {

    @AssertTrue(message = "Password must contain 16 to 72 UTF-8 bytes.")
    @JsonIgnore
    public boolean isPasswordValid() {
        return PasswordPolicy.isValid(password);
    }

    @Override
    public String toString() {
        return "CreateUserRequest[redacted]";
    }
}
