package dev.apphub.api.project;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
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
@RequestMapping("/api/v1/portal")
public class PortalController {
    private final ProjectMetadataService metadata;
    private final PortalInteractionService interactions;

    public PortalController(ProjectMetadataService metadata, PortalInteractionService interactions) {
        this.metadata = metadata;
        this.interactions = interactions;
    }

    @GetMapping("/apps")
    ProjectMetadataService.PortalApps apps(@RequestParam(defaultValue = "0") @Min(0) int page,
                                           @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
                                           @RequestParam(required = false) String category) {
        return metadata.listPortalApps(page, size, category);
    }

    @PostMapping("/visits/projects/{projectId}")
    ResponseEntity<Void> recordProjectVisit(@PathVariable @Min(1) long projectId) {
        interactions.recordProjectVisit(projectId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/visits/custom-apps/{customAppId}")
    ResponseEntity<Void> recordCustomAppVisit(@PathVariable @Min(1) long customAppId) {
        interactions.recordCustomAppVisit(customAppId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/interactions")
    PortalInteractionService.PortalInteractionList interactions() {
        return interactions.listInteractions();
    }

    @PutMapping("/likes/projects/{projectId}")
    PortalInteractionService.LikeState likeProject(@PathVariable @Min(1) long projectId,
                                                   @Valid @RequestBody LikeBody body) {
        return interactions.setProjectLike(projectId, body.liked());
    }

    @PutMapping("/likes/custom-apps/{customAppId}")
    PortalInteractionService.LikeState likeCustomApp(@PathVariable @Min(1) long customAppId,
                                                     @Valid @RequestBody LikeBody body) {
        return interactions.setCustomAppLike(customAppId, body.liked());
    }

    public record LikeBody(@NotNull Boolean liked) {
    }
}
