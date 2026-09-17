package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.ExecutionJob;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.project.ProjectRoot;
import dev.apphub.core.project.RootPathPolicy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Queues a controlled scan of one registered root. The task binds a server-derived idempotency scope so a
 * replay returns the original job instead of enqueueing a second scan; it never executes project scripts.
 */
@Service
public class ScanService {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private final RootService roots;
    private final ExecutionJobRepository jobs;
    private final ActorService actors;
    private final AuditService audit;

    public ScanService(RootService roots, ExecutionJobRepository jobs, ActorService actors, AuditService audit) {
        this.roots = roots;
        this.jobs = jobs;
        this.actors = actors;
        this.audit = audit;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskAccepted scan(long rootId, String idempotencyKey, String traceId) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters of A-Z, a-z, 0-9, dot, underscore, colon or dash.");
        }
        ProjectRoot root = roots.requireEnabledRoot(rootId);
        Long actorId = actors.currentUserId();
        String scope = "root:" + rootId;
        String requestHash = RootPathPolicy.sha256("SCAN:" + scope);
        Optional<ExecutionJob> existing = jobs.findByRequestedByAndIdempotencyScopeAndTypeAndIdempotencyKey(
                actorId, scope, "SCAN", idempotencyKey);
        if (existing.isPresent()) {
            ExecutionJob replay = existing.get();
            if (!replay.getRequestHash().equals(requestHash)) {
                throw new DomainException(409, "IDEMPOTENCY_KEY_REUSED",
                        "The idempotency key was already used for different input.");
            }
            return new TaskAccepted(replay.getId().toString(), replay.getStatus());
        }
        ExecutionJob job = jobs.saveAndFlush(ExecutionJob.rootScan(root.getId(), actorId, "{}", idempotencyKey,
                requestHash, traceId));
        audit.record(actorId, null, "SCAN_QUEUE", "ROOT", root.getId().toString(), "SUCCESS",
                "Queued a controlled root scan.", traceId);
        return new TaskAccepted(job.getId().toString(), job.getStatus());
    }

    public record TaskAccepted(String jobId, String status) {
    }
}
