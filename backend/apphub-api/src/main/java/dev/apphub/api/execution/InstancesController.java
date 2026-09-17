package dev.apphub.api.execution;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Managed instance observations: desired state, observed lifecycle and health, never process secrets. */
@RestController
public class InstancesController {
    private final InstanceQueryService instances;

    public InstancesController(InstanceQueryService instances) {
        this.instances = instances;
    }

    @GetMapping("/api/v1/projects/{projectId}/instances")
    InstanceQueryService.InstancesPage list(@PathVariable @Min(1) long projectId,
                                            @RequestParam(defaultValue = "0") @Min(0) int page,
                                            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return instances.list(projectId, page, size);
    }
}
