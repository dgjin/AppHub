package dev.apphub.api.execution;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.ExecutionJob;
import dev.apphub.core.execution.ExecutionJobRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Read access to observed task state. Status, exit code and error code are the stored observations of what
 * actually happened; a queued or running job is presented as such, and an unobserved terminal state stays
 * UNKNOWN instead of a guessed success. Root scans require an administrator, project jobs require membership.
 */
@Service
public class JobQueryService {
    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> STATUSES =
            Set.of("QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT", "UNKNOWN");
    private static final Set<String> SORT_FIELDS = Set.of("id", "requestedAt");

    private final ExecutionJobRepository jobs;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;

    public JobQueryService(ExecutionJobRepository jobs, ProjectAuthorizationService authorization,
                           ActorService actors) {
        this.jobs = jobs;
        this.authorization = authorization;
        this.actors = actors;
    }

    @Transactional(readOnly = true)
    public JobView get(long jobId) {
        ExecutionJob job = jobs.findById(jobId)
                .orElseThrow(() -> new DomainException(404, "JOB_NOT_FOUND", "The job was not found."));
        requireVisible(job);
        return view(job);
    }

    @Transactional(readOnly = true)
    public JobPage list(int page, int size, Long projectId, String status, String sort, String direction) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new DomainException(400, "INVALID_REQUEST", "Invalid pagination parameters.");
        }
        if (status != null && !STATUSES.contains(status)) {
            throw new DomainException(400, "INVALID_PARAMETERS", "Unknown job status filter.");
        }
        String field = sort == null ? "requestedAt" : sort;
        if (!SORT_FIELDS.contains(field)) {
            throw new DomainException(400, "INVALID_PARAMETERS", "Unknown job sort field.");
        }
        String order = direction == null ? "asc" : direction;
        if (!"asc".equals(order) && !"desc".equals(order)) {
            throw new DomainException(400, "INVALID_PARAMETERS", "Unknown sort direction.");
        }
        Long actorId = actors.currentUserId();
        // The query keeps root scans ADMIN-only on its own; this is only the membership fast path.
        boolean admin = actors.isAdmin();
        if (projectId != null) {
            authorization.require(actorId, projectId, ProjectAction.VIEW);
        }
        // The contract sorts on "requestedAt", which is the stored creation instant.
        String property = "requestedAt".equals(field) ? "createdAt" : "id";
        Sort sortOrder = Sort.by("desc".equals(order) ? Sort.Direction.DESC : Sort.Direction.ASC, property);
        Page<ExecutionJob> window = jobs.findAuthorized(actorId, admin, projectId, status,
                PageRequest.of(page, size, sortOrder));
        List<JobView> items = window.getContent().stream().map(JobQueryService::view).toList();
        return new JobPage(items, page, size, window.getTotalElements());
    }

    private void requireVisible(ExecutionJob job) {
        if (job.getProjectId() == null) {
            // A root scan has no project; only an administrator may read it.
            actors.requireAdmin();
            return;
        }
        authorization.require(actors.currentUserId(), job.getProjectId(), ProjectAction.VIEW);
    }

    /**
     * Cleanup outcome is only exposed when the runner actually produced one; pending CLEANUP work stays null
     * rather than a fabricated result. Trace id is the request trace shared with the audit record.
     */
    private static JobView view(ExecutionJob job) {
        return new JobView(Long.toString(job.getId()), id(job.getProjectId()), Long.toString(job.getRootId()),
                id(job.getTargetId()), job.getType(), job.getStatus(), id(job.getScriptId()),
                id(job.getScriptVersionId()), id(job.getBuildScriptVersionId()), id(job.getStartScriptVersionId()),
                id(job.getConfigVersionId()), id(job.getCleanupPlanId()), Long.toString(job.getRequestedBy()),
                job.getCreatedAt(), job.getStartedAt(), job.getFinishedAt(), job.getExitCode(),
                job.getErrorCode(), job.getTraceId(), job.isCancelRequested(), null);
    }

    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    public record JobPage(List<JobView> items, int page, int size, long total) {
    }

    public record JobView(String id, String projectId, String rootId, String targetId, String type, String status,
                          String scriptId, String scriptVersionId, String buildScriptVersionId,
                          String startScriptVersionId, String configVersionId, String cleanupPlanId,
                          String requestedBy, Instant requestedAt, Instant startedAt, Instant finishedAt,
                          Integer exitCode, String errorCode, String traceId, boolean cancelRequested,
                          Object cleanupResult) {
    }
}
