package dev.apphub.api.project;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * One rollback submission for a registered target. The body is read as a raw tree so undeclared properties
 * are refused before binding, and If-Match carries the selected target's etag: the request names exactly
 * one releaseId, never a release, configuration, artifact path or command of its own choosing.
 */
@RestController
public class RollbacksController {
    private final RollbackService rollbacks;

    public RollbacksController(RollbackService rollbacks) {
        this.rollbacks = rollbacks;
    }

    @PostMapping("/api/v1/targets/{targetId}/rollbacks")
    ResponseEntity<RollbackService.TaskAccepted> rollback(@PathVariable @Min(1) long targetId,
                                                          @RequestBody JsonNode body,
                                                          @RequestHeader(value = "If-Match", required = false)
                                                          String ifMatch,
                                                          @RequestHeader(value = "Idempotency-Key",
                                                                  required = false) String idempotencyKey,
                                                          HttpServletRequest request) {
        return ResponseEntity.accepted().body(rollbacks.rollback(targetId, body, EntityTags.require(ifMatch),
                idempotencyKey, TraceIdFilter.traceId(request)));
    }
}
