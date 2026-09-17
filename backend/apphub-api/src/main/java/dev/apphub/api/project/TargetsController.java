package dev.apphub.api.project;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/targets")
public class TargetsController {
    private final TargetService targets;

    public TargetsController(TargetService targets) {
        this.targets = targets;
    }

    @GetMapping
    ResponseEntity<TargetService.TargetList> list(@PathVariable @Min(1) long projectId) {
        TargetService.TargetList registry = targets.list(projectId);
        return ResponseEntity.ok().eTag(EntityTags.format(registry.version())).body(registry);
    }

    /**
     * Replaces the whole registry. The body is read as a raw tree so undeclared properties such as
     * buildCommand/startCommand are refused before any binding could silently drop them.
     */
    @PutMapping
    ResponseEntity<TargetService.TargetList> replace(@PathVariable @Min(1) long projectId,
                                                     @RequestBody JsonNode body,
                                                     @RequestHeader(value = "If-Match", required = false)
                                                     String ifMatch,
                                                     HttpServletRequest request) {
        TargetService.TargetList registry = targets.replace(projectId, body, EntityTags.require(ifMatch),
                TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(EntityTags.format(registry.version())).body(registry);
    }
}
