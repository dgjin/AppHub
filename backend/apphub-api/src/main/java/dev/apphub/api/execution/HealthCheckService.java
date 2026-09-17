package dev.apphub.api.execution;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.DeploymentTarget;
import dev.apphub.core.execution.DeploymentTargetRepository;
import dev.apphub.core.execution.ExecutionJob;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.RootPathPolicy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Queues one real health probe for a registered target. The caller names only the target: the probe
 * configuration (port, path and timeout) is frozen here from the approved registry row, so no arbitrary
 * URL, redirect target, body or command text can travel with the task. A 202 means a queued probe, never
 * a health verdict; only the runner's real measurement produces UP/DOWN.
 */
@Service
public class HealthCheckService {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private final ExecutionJobRepository jobs;
    private final DeploymentTargetRepository targets;
    private final ProjectRepository projects;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final ObjectMapper json;

    public HealthCheckService(ExecutionJobRepository jobs, DeploymentTargetRepository targets,
                              ProjectRepository projects, ProjectAuthorizationService authorization,
                              ActorService actors, AuditService audit, ObjectMapper json) {
        this.jobs = jobs;
        this.targets = targets;
        this.projects = projects;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskAccepted enqueue(long targetId, String idempotencyKey, String traceId) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters of A-Z, a-z, 0-9, dot, underscore, colon or dash.");
        }
        DeploymentTarget target = targets.findById(targetId)
                .orElseThrow(() -> new DomainException(404, "TARGET_NOT_FOUND",
                        "The deployment target was not found."));
        Long actorId = actors.currentUserId();
        authorization.require(actorId, target.getProjectId(), ProjectAction.RUN);
        // The probe destination is a local managed process; the reserved container driver is refused here
        // as well, so probing can never become a scan of an arbitrary container network location.
        if (!"LOCAL_PROCESS".equals(target.getDriver())) {
            throw new DomainException(400, "UNSUPPORTED_DRIVER",
                    "The CONTAINER driver is reserved and is not supported in this release.");
        }
        String payload = payload(target);
        String requestHash = RootPathPolicy.sha256(payload + "|" + idempotencyKey + "|" + actorId);
        Optional<ExecutionJob> existing = jobs.findByRequestedByAndIdempotencyScopeAndTypeAndIdempotencyKey(
                actorId, "project:" + target.getProjectId(), "HEALTH_CHECK", idempotencyKey);
        if (existing.isPresent()) {
            ExecutionJob replay = existing.get();
            if (!replay.getRequestHash().equals(requestHash)) {
                throw new DomainException(409, "IDEMPOTENCY_KEY_REUSED",
                        "The idempotency key was already used for a different request.");
            }
            return new TaskAccepted(replay.getId().toString(), replay.getStatus());
        }
        Project project = projects.findById(target.getProjectId()).orElseThrow();
        ExecutionJob job = jobs.saveAndFlush(ExecutionJob.healthCheckJob(target.getProjectId(),
                project.getRootId(), target.getId(), payload, actorId, idempotencyKey, requestHash, traceId));
        audit.record(actorId, target.getProjectId(), "HEALTH_CHECK_QUEUE", "TARGET", target.getId().toString(),
                "SUCCESS", "Queued a real probe for the " + target.getEnvironment() + " target.", traceId);
        return new TaskAccepted(job.getId().toString(), job.getStatus());
    }

    /** The approved probe destination, frozen at enqueue time; the payload carries no caller input. */
    private String payload(DeploymentTarget target) {
        ObjectNode payload = json.createObjectNode();
        payload.put("targetId", target.getId().toString());
        payload.put("port", target.getPort());
        payload.put("healthPath", target.getHealthPath());
        payload.put("healthTimeoutSeconds", target.getHealthTimeoutSeconds());
        return payload.toString();
    }

    public record TaskAccepted(String jobId, String status) {
    }
}
