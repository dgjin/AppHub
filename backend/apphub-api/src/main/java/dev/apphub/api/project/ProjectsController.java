package dev.apphub.api.project;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/projects")
public class ProjectsController {
    private final ProjectQueryService projects;
    private final ProjectMetadataService metadata;

    public ProjectsController(ProjectQueryService projects, ProjectMetadataService metadata) {
        this.projects = projects;
        this.metadata = metadata;
    }

    @GetMapping
    ProjectQueryService.ProjectsPage list(
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) @Size(max = 200) String q,
            @RequestParam(required = false) String ecosystem,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Boolean favorite,
            @RequestParam(required = false) @Min(1) Long rootId,
            @RequestParam(defaultValue = "name") String sort,
            @RequestParam(defaultValue = "asc") @Pattern(regexp = "asc|desc") String direction) {
        return projects.list(page, size, q, ecosystem, status, favorite, rootId, sort, direction);
    }

    @GetMapping("/{projectId}")
    ResponseEntity<ProjectQueryService.ProjectView> get(@PathVariable @Min(1) long projectId) {
        ProjectQueryService.ProjectView project = projects.get(projectId);
        return ResponseEntity.ok().eTag(EntityTags.format(project.version())).body(project);
    }

    @PostMapping("/{projectId}/archive")
    ResponseEntity<Void> archive(@PathVariable @Min(1) long projectId,
                                 @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                 HttpServletRequest request) {
        projects.archive(projectId, EntityTags.require(ifMatch), TraceIdFilter.traceId(request));
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{projectId}/favorite")
    FavoriteResponse favorite(@PathVariable @Min(1) long projectId, @Valid @RequestBody FavoriteRequest body) {
        return new FavoriteResponse(metadata.setFavorite(projectId, body.favorite()));
    }

    @PutMapping("/{projectId}/tags")
    ResponseEntity<TagsResponse> tags(@PathVariable @Min(1) long projectId, @Valid @RequestBody TagsRequest body,
                                      @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                      HttpServletRequest request) {
        List<String> saved = metadata.setTags(projectId, body.tags(), EntityTags.require(ifMatch),
                TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(EntityTags.format(projectVersion(projectId))).body(new TagsResponse(saved));
    }

    @GetMapping("/{projectId}/portal")
    ResponseEntity<ProjectQueryService.PortalView> portal(@PathVariable @Min(1) long projectId) {
        ProjectQueryService.PortalView view =
                ProjectQueryService.PortalView.from(metadata.requirePortal(projectId));
        // The contract declares an ETag on the read; it is the portal row version,
        // the same precondition the replace endpoint expects.
        return ResponseEntity.ok().eTag(EntityTags.format(view.version())).body(view);
    }

    @PutMapping("/{projectId}/portal")
    ResponseEntity<ProjectQueryService.PortalView> savePortal(@PathVariable @Min(1) long projectId,
                                                             @Valid @RequestBody PortalBody body,
                                                             @RequestHeader(value = "If-Match", required = false)
                                                             String ifMatch,
                                                             HttpServletRequest request) {
        var saved = metadata.savePortal(projectId, new ProjectMetadataService.PortalInput(body.title(),
                        body.description(), body.category(), body.iconType(), body.externalUrl(), body.docUrl(),
                        body.published(), body.badge(), body.version()),
                EntityTags.require(ifMatch), TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(EntityTags.format(saved.getVersion()))
                .body(ProjectQueryService.PortalView.from(saved));
    }

    private long projectVersion(long projectId) {
        return projects.get(projectId).version();
    }

    public record FavoriteRequest(boolean favorite) {
    }

    public record FavoriteResponse(boolean favorite) {
    }

    public record TagsRequest(@Size(max = 20) List<@NotBlank @Size(max = 40) String> tags) {
    }

    public record TagsResponse(List<String> tags) {
    }

    public record PortalBody(@NotBlank @Size(max = 200) String title, @Size(max = 4000) String description,
                             @Size(max = 64) String category, @Pattern(regexp =
                                     "DEFAULT|CODE|WEB|SERVICE|DATABASE") String iconType,
                             @Size(max = 2048) String externalUrl, @Size(max = 2048) String docUrl,
                             boolean published, @Size(max = 40) String badge, @Min(0) long version) {
    }
}
