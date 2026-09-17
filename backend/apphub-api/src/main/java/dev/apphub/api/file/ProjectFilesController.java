package dev.apphub.api.file;

import dev.apphub.api.web.TraceIdFilter;
import dev.apphub.core.error.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.List;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/files")
public class ProjectFilesController {
    /** Only these query keys are meaningful; anything else, including reveal, is a client error. */
    private static final List<String> ALLOWED_QUERY_KEYS = List.of("relativePath");

    private final ControlledFileService files;

    public ProjectFilesController(ControlledFileService files) {
        this.files = files;
    }

    @GetMapping
    ResponseEntity<ControlledFileService.FileView> read(@PathVariable @Min(1) long projectId,
                                                        HttpServletRequest request) {
        requireOnlyKnownQueryKeys(request);
        String[] values = request.getParameterValues("relativePath");
        if (values == null || values.length != 1) {
            // A repeated parameter would otherwise silently resolve to its first value.
            throw new DomainException(400, "INVALID_PATH", "relativePath must be supplied exactly once.");
        }
        ControlledFileService.FileView file = files.read(projectId, values[0]);
        return ResponseEntity.ok().eTag(file.etag()).body(file);
    }

    @PutMapping
    ResponseEntity<ControlledFileService.FileView> write(@PathVariable @Min(1) long projectId,
                                                         @Valid @RequestBody WriteFile body,
                                                         @RequestHeader(value = "If-Match", required = false)
                                                         String ifMatch,
                                                         HttpServletRequest request) {
        requireOnlyKnownQueryKeys(request);
        ControlledFileService.FileView file = files.write(projectId, body.relativePath(), body.content(), ifMatch,
                TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(file.etag()).body(file);
    }

    private static void requireOnlyKnownQueryKeys(HttpServletRequest request) {
        for (String name : Collections.list(request.getParameterNames())) {
            if (!ALLOWED_QUERY_KEYS.contains(name)) {
                throw new DomainException(400, "INVALID_REQUEST",
                        "Unknown query parameter: " + name);
            }
        }
    }

    public record WriteFile(@NotNull String relativePath, @NotNull String content) {
    }
}
