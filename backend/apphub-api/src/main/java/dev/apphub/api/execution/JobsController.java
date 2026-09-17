package dev.apphub.api.execution;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Observed task state reads: stored status/exit/error observations, never a health or success claim. */
@RestController
public class JobsController {
    private final JobQueryService jobs;

    public JobsController(JobQueryService jobs) {
        this.jobs = jobs;
    }

    @GetMapping("/api/v1/jobs")
    JobQueryService.JobPage list(@RequestParam(defaultValue = "0") @Min(0) int page,
                                 @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
                                 @RequestParam(required = false) @Min(1) Long projectId,
                                 @RequestParam(required = false) String status,
                                 @RequestParam(required = false) String sort,
                                 @RequestParam(required = false) String direction) {
        return jobs.list(page, size, projectId, status, sort, direction);
    }

    @GetMapping("/api/v1/jobs/{jobId}")
    JobQueryService.JobView get(@PathVariable @Min(1) long jobId) {
        return jobs.get(jobId);
    }
}
