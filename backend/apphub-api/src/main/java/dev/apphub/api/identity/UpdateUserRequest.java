package dev.apphub.api.identity;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record UpdateUserRequest(
        @NotNull Boolean enabled,
        @NotBlank @Pattern(regexp = "ADMIN|USER") String globalRole) { }
