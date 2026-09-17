package dev.apphub.api.ai;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * The contract's ExplanationRequest: an authorized project, the untrusted question text and an optional
 * job of that same project. Ids travel as strings exactly like every other contract id; unknown fields are
 * not bound to anything.
 */
public record ExplanationRequest(
        @NotBlank @Pattern(regexp = "^[1-9][0-9]{0,18}$") String projectId,
        @NotBlank @Size(max = 8000) @Pattern(regexp = "(?s).*\\S.*") String prompt,
        @Pattern(regexp = "^[1-9][0-9]{0,18}$") String jobId) {
}
