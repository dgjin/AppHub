package dev.apphub.api.ai;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * One bounded, redacted AI explanation. The reply is untrusted advice with a trace id for the matching
 * audit record, is never cached, and this endpoint triggers no execution: the provider key stays
 * server-side and is only ever used by the upstream client.
 */
@RestController
public class AiController {
    private final AiExplanationService explanations;

    public AiController(AiExplanationService explanations) {
        this.explanations = explanations;
    }

    @PostMapping("/api/v1/ai/explanations")
    ResponseEntity<AiExplanationService.Explanation> explain(@Valid @RequestBody ExplanationRequest body,
                                                             HttpServletRequest request) {
        AiExplanationService.Explanation explanation = explanations.explain(
                Long.parseLong(body.projectId()),
                body.prompt(),
                body.jobId() == null ? null : Long.parseLong(body.jobId()),
                TraceIdFilter.traceId(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(explanation);
    }
}
