package dev.apphub.api.legacy;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/admin/imports")
public class LegacyImportsController {
    private final LegacyImportService imports;

    public LegacyImportsController(LegacyImportService imports) {
        this.imports = imports;
    }

    /** Dry run: parses and validates a staged package without performing any business write. */
    @PostMapping("/preview")
    LegacyImportService.Preview preview(@Valid @RequestBody LegacyImportService.ImportRequest body) {
        return imports.preview(body);
    }

    @PostMapping
    ResponseEntity<LegacyImportService.Result> importPackage(
            @Valid @RequestBody LegacyImportService.ImportRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) {
        LegacyImportService.Result result = imports.importPackage(body, idempotencyKey,
                TraceIdFilter.traceId(request));
        return ResponseEntity.created(URI.create("/api/v1/admin/imports/" + result.id()))
                .body(result);
    }
}
