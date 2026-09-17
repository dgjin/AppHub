package dev.apphub.api.config;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/config-versions")
public class ConfigVersionsController {
    private final ConfigVersionService versions;

    public ConfigVersionsController(ConfigVersionService versions) {
        this.versions = versions;
    }

    @PostMapping
    ResponseEntity<ConfigVersionService.ConfigVersionView> create(
            @PathVariable @Min(1) long projectId,
            @Valid @RequestBody ConfigVersionService.CreateConfigVersionRequest body,
            HttpServletRequest request) {
        ConfigVersionService.ConfigVersionView created = versions.create(projectId, body, TraceIdFilter.traceId(request));
        return ResponseEntity.created(URI.create("/api/v1/projects/" + projectId + "/config-versions/" + created.id()))
                .body(created);
    }

    @GetMapping
    ConfigVersionService.ConfigVersionPage list(@PathVariable @Min(1) long projectId,
                                                @RequestParam @NotBlank String relativePath,
                                                @RequestParam(defaultValue = "0") @Min(0) int page,
                                                @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return versions.list(projectId, relativePath, page, size);
    }

    @GetMapping("/{configVersionId}")
    ConfigVersionService.ConfigVersionView get(@PathVariable @Min(1) long projectId,
                                               @PathVariable @Min(1) long configVersionId) {
        return versions.get(projectId, configVersionId);
    }
}
