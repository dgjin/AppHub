package dev.apphub.api.execution;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Queues one real probe for a registered target. There is no request body: the destination comes from the
 * approved registry row only, so a caller can never supply a URL, redirect target or probe parameters.
 */
@RestController
public class HealthCheckController {
    private final HealthCheckService probes;

    public HealthCheckController(HealthCheckService probes) {
        this.probes = probes;
    }

    @PostMapping("/api/v1/targets/{targetId}/health-checks")
    ResponseEntity<HealthCheckService.TaskAccepted> check(@PathVariable @Min(1) long targetId,
                                                          @RequestHeader(value = "Idempotency-Key",
                                                                  required = false) String idempotencyKey,
                                                          HttpServletRequest request) {
        return ResponseEntity.accepted().body(probes.enqueue(targetId, idempotencyKey,
                TraceIdFilter.traceId(request)));
    }
}
