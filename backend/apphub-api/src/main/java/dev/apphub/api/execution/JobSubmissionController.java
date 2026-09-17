package dev.apphub.api.execution;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** One-shot command and managed-service submission; both pin an approved script version at enqueue time. */
@RestController
public class JobSubmissionController {
    private final JobSubmissionService submissions;

    public JobSubmissionController(JobSubmissionService submissions) {
        this.submissions = submissions;
    }

    @PostMapping("/api/v1/projects/{projectId}/commands")
    ResponseEntity<JobSubmissionService.TaskAccepted> command(@PathVariable @Min(1) long projectId,
                                                              @Valid @RequestBody JobSubmissionService.ExecuteRequest body,
                                                              @RequestHeader(value = "Idempotency-Key",
                                                                      required = false) String idempotencyKey,
                                                              HttpServletRequest request) {
        return ResponseEntity.accepted().body(submissions.submit(projectId, Long.parseLong(body.scriptId()),
                "COMMAND", body, idempotencyKey, TraceIdFilter.traceId(request)));
    }

    @PostMapping("/api/v1/projects/{projectId}/runs")
    ResponseEntity<JobSubmissionService.TaskAccepted> run(@PathVariable @Min(1) long projectId,
                                                          @Valid @RequestBody JobSubmissionService.ExecuteRequest body,
                                                          @RequestHeader(value = "Idempotency-Key",
                                                                  required = false) String idempotencyKey,
                                                          HttpServletRequest request) {
        return ResponseEntity.accepted().body(submissions.submit(projectId, Long.parseLong(body.scriptId()),
                "SERVICE", body, idempotencyKey, TraceIdFilter.traceId(request)));
    }
}
