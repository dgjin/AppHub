package dev.apphub.api.execution;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}/logs")
public class JobLogsController {
    private final JobLogService logs;

    public JobLogsController(JobLogService logs) {
        this.logs = logs;
    }

    @GetMapping
    ResponseEntity<JobLogService.LogChunk> chunk(@PathVariable @Min(1) long jobId,
                                                 @RequestParam(required = false) String cursor,
                                                 @RequestParam(defaultValue = "16384")
                                                 @Min(1) @Max(65536) int limitBytes) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(logs.chunk(jobId, cursor, limitBytes));
    }
}
