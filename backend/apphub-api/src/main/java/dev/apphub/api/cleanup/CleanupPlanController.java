package dev.apphub.api.cleanup;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/projects/{projectId}")
public class CleanupPlanController {
    private final CleanupPlanService plans;

    public CleanupPlanController(CleanupPlanService plans) {
        this.plans = plans;
    }

    @PostMapping("/cleanup-plans")
    ResponseEntity<CleanupPlanService.PlanView> create(@PathVariable @Min(1) long projectId,
                                                       @Valid @RequestBody CleanupPlanService.CreatePlanRequest body,
                                                       HttpServletRequest request) {
        CleanupPlanService.PlanView plan = plans.create(projectId, body, TraceIdFilter.traceId(request));
        return ResponseEntity.created(URI.create("/api/v1/projects/" + projectId + "/cleanup-plans/" + plan.planId()))
                .body(plan);
    }

    @GetMapping("/cleanup-plans/{planId}")
    CleanupPlanService.PlanView get(@PathVariable @Min(1) long projectId, @PathVariable @Min(1) long planId) {
        return plans.get(projectId, planId);
    }

    /** Confirmation names only planId and version; a target or path in the body is never accepted. */
    @PostMapping("/cleanups")
    ResponseEntity<CleanupPlanService.Confirmation> confirm(
            @PathVariable @Min(1) long projectId,
            @Valid @RequestBody CleanupPlanService.ConfirmRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) {
        return ResponseEntity.accepted()
                .body(plans.confirm(projectId, body, idempotencyKey, TraceIdFilter.traceId(request)));
    }
}
