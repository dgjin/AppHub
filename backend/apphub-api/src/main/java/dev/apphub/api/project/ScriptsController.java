package dev.apphub.api.project;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/scripts")
public class ScriptsController {
    private final ScriptService scripts;

    public ScriptsController(ScriptService scripts) {
        this.scripts = scripts;
    }

    @GetMapping
    ScriptService.ScriptsPage list(@PathVariable @Min(1) long projectId,
                                   @RequestParam(defaultValue = "0") @Min(0) int page,
                                   @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return scripts.list(projectId, page, size);
    }

    @PostMapping
    ResponseEntity<ProjectQueryService.ScriptView> create(@PathVariable @Min(1) long projectId,
                                                          @Valid @RequestBody ScriptService.CreateScriptBody body,
                                                          HttpServletRequest request) {
        var created = scripts.create(projectId, body, TraceIdFilter.traceId(request));
        return ResponseEntity.created(URI.create("/api/v1/projects/" + projectId + "/scripts/" + created.id()))
                .eTag(EntityTags.format(created.version())).body(created);
    }

    @GetMapping("/{scriptId}")
    ResponseEntity<ProjectQueryService.ScriptView> get(@PathVariable @Min(1) long projectId,
                                                       @PathVariable @Min(1) long scriptId) {
        var script = scripts.get(projectId, scriptId);
        return ResponseEntity.ok().eTag(EntityTags.format(script.version())).body(script);
    }

    @PutMapping("/{scriptId}")
    ResponseEntity<ProjectQueryService.ScriptView> update(@PathVariable @Min(1) long projectId,
                                                          @PathVariable @Min(1) long scriptId,
                                                          @Valid @RequestBody ScriptService.UpdateScriptBody body,
                                                          @RequestHeader(value = "If-Match", required = false)
                                                          String ifMatch,
                                                          HttpServletRequest request) {
        var script = scripts.update(projectId, scriptId, body, EntityTags.require(ifMatch),
                TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(EntityTags.format(script.version())).body(script);
    }

    @DeleteMapping("/{scriptId}")
    ResponseEntity<Void> archive(@PathVariable @Min(1) long projectId, @PathVariable @Min(1) long scriptId,
                                 @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                 HttpServletRequest request) {
        scripts.archive(projectId, scriptId, EntityTags.require(ifMatch), TraceIdFilter.traceId(request));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{scriptId}/versions")
    ScriptService.ScriptVersionPage listVersions(@PathVariable @Min(1) long projectId,
                                                 @PathVariable @Min(1) long scriptId,
                                                 @RequestParam(defaultValue = "0") @Min(0) int page,
                                                 @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return scripts.listVersions(projectId, scriptId, page, size);
    }

    @PostMapping("/{scriptId}/versions")
    ResponseEntity<ScriptService.ScriptVersionView> appendVersion(
            @PathVariable @Min(1) long projectId, @PathVariable @Min(1) long scriptId,
            @Valid @RequestBody ScriptService.DefinitionBody body,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            HttpServletRequest request) {
        var appended = scripts.appendVersion(projectId, scriptId, body, EntityTags.require(ifMatch),
                TraceIdFilter.traceId(request));
        return ResponseEntity.created(URI.create("/api/v1/projects/" + projectId + "/scripts/" + scriptId
                        + "/versions/" + appended.version().id()))
                .eTag(EntityTags.format(appended.script().version())).body(appended.version());
    }

    @GetMapping("/{scriptId}/versions/{scriptVersionId}")
    ScriptService.ScriptVersionView getVersion(@PathVariable @Min(1) long projectId,
                                               @PathVariable @Min(1) long scriptId,
                                               @PathVariable @Min(1) long scriptVersionId) {
        return scripts.getVersion(projectId, scriptId, scriptVersionId);
    }
}
