package dev.apphub.api.project;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * One version-pinned deployment submission and its append-only history. The body is read as a raw tree so
 * undeclared properties are refused before binding, and If-Match carries the selected target's etag, not a
 * job or registry version. History reads repeat current authorization and report stored execution status
 * only, never a health claim.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/deployments")
public class DeploymentsController {
    private final DeploymentService deployments;
    private final DeploymentQueryService history;

    public DeploymentsController(DeploymentService deployments, DeploymentQueryService history) {
        this.deployments = deployments;
        this.history = history;
    }

    @GetMapping
    DeploymentQueryService.DeploymentPage list(@PathVariable @Min(1) long projectId,
                                               @RequestParam(required = false) @Min(1) Long targetId,
                                               @RequestParam(defaultValue = "0") @Min(0) int page,
                                               @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return history.list(projectId, targetId, page, size);
    }

    @PostMapping
    ResponseEntity<DeploymentService.TaskAccepted> deploy(@PathVariable @Min(1) long projectId,
                                                          @RequestBody JsonNode body,
                                                          @RequestHeader(value = "If-Match", required = false)
                                                          String ifMatch,
                                                          @RequestHeader(value = "Idempotency-Key",
                                                                  required = false) String idempotencyKey,
                                                          HttpServletRequest request) {
        return ResponseEntity.accepted().body(deployments.deploy(projectId, body, EntityTags.require(ifMatch),
                idempotencyKey, TraceIdFilter.traceId(request)));
    }
}
