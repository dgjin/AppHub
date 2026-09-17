package dev.apphub.api.secret;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/secrets")
public class SecretsController {
    private final SecretService secrets;

    public SecretsController(SecretService secrets) {
        this.secrets = secrets;
    }

    @GetMapping
    SecretService.SecretPage list(@PathVariable @Min(1) long projectId,
                                  @RequestParam(defaultValue = "0") @Min(0) int page,
                                  @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return secrets.list(projectId, page, size);
    }

    @PutMapping("/{secretName}")
    SecretService.SecretMeta put(@PathVariable @Min(1) long projectId, @PathVariable String secretName,
                                 @Valid @RequestBody SecretService.PutSecret body, HttpServletRequest request) {
        return secrets.put(projectId, secretName, body, TraceIdFilter.traceId(request));
    }

    /** The only endpoint that returns plaintext, and only after a persisted redacted audit entry. */
    @PostMapping("/{secretName}/reveal")
    ResponseEntity<SecretService.Revealed> reveal(@PathVariable @Min(1) long projectId,
                                                  @PathVariable String secretName,
                                                  @Valid @RequestBody SecretService.RevealRequest body,
                                                  HttpServletRequest request) {
        SecretService.Revealed revealed = secrets.reveal(projectId, secretName, body,
                TraceIdFilter.traceId(request));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .body(revealed);
    }
}
