package dev.apphub.api.execution;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Managed instance observations: desired state, observed lifecycle and health, never process secrets. */
@RestController
public class InstancesController {
    private final InstanceQueryService instances;
    private final StopInstanceService stops;

    public InstancesController(InstanceQueryService instances, StopInstanceService stops) {
        this.instances = instances;
        this.stops = stops;
    }

    @GetMapping("/api/v1/projects/{projectId}/instances")
    InstanceQueryService.InstancesPage list(@PathVariable @Min(1) long projectId,
                                            @RequestParam(defaultValue = "0") @Min(0) int page,
                                            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return instances.list(projectId, page, size);
    }

    /** No request body: the instance row is the only authority for what will be stopped. */
    @PostMapping("/api/v1/instances/{instanceId}/stop")
    ResponseEntity<StopInstanceService.TaskAccepted> stop(@PathVariable @Min(1) long instanceId,
                                                          @RequestHeader(value = "Idempotency-Key",
                                                                  required = false) String idempotencyKey,
                                                          HttpServletRequest request) {
        return ResponseEntity.accepted().body(stops.enqueue(instanceId, idempotencyKey,
                TraceIdFilter.traceId(request)));
    }
}
