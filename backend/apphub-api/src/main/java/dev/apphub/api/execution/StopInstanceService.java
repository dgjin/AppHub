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
import dev.apphub.core.execution.ServiceInstance;
import dev.apphub.core.execution.ServiceInstanceRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.RootPathPolicy;
import dev.apphub.core.release.DeploymentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Queues one runtime stop for an exact managed instance. The caller names only the instance: the project,
 * the target and the frozen stop payload are resolved here from the stored row, so a stop can only ever
 * name a registered instance of an authorized project. A 202 means a queued stop, never a stopped process;
 * only the runner's confirmed signal produces STOPPED.
 */
@Service
public class StopInstanceService {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private final ExecutionJobRepository jobs;
    private final ServiceInstanceRepository instances;
    private final DeploymentTargetRepository targets;
    private final DeploymentRepository deployments;
    private final ProjectRepository projects;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final ObjectMapper json;

    public StopInstanceService(ExecutionJobRepository jobs, ServiceInstanceRepository instances,
                               DeploymentTargetRepository targets, DeploymentRepository deployments,
                               ProjectRepository projects, ProjectAuthorizationService authorization,
                               ActorService actors, AuditService audit, ObjectMapper json) {
        this.jobs = jobs;
        this.instances = instances;
        this.targets = targets;
        this.deployments = deployments;
        this.projects = projects;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskAccepted enqueue(long instanceId, String idempotencyKey, String traceId) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters of A-Z, a-z, 0-9, dot, underscore, colon or dash.");
        }
        ServiceInstance instance = instances.findById(instanceId)
                .orElseThrow(() -> new DomainException(404, "INSTANCE_NOT_FOUND",
                        "The service instance was not found."));
        Long actorId = actors.currentUserId();
        authorization.require(actorId, instance.getProjectId(), ProjectAction.STOP);
        String payload = payload(instance);
        String requestHash = RootPathPolicy.sha256(payload + "|" + idempotencyKey + "|" + actorId);
        Optional<ExecutionJob> existing = jobs.findByRequestedByAndIdempotencyScopeAndTypeAndIdempotencyKey(
                actorId, "project:" + instance.getProjectId(), "STOP", idempotencyKey);
        if (existing.isPresent()) {
            ExecutionJob replay = existing.get();
            if (!replay.getRequestHash().equals(requestHash)) {
                throw new DomainException(409, "IDEMPOTENCY_KEY_REUSED",
                        "The idempotency key was already used for a different request.");
            }
            return new TaskAccepted(replay.getId().toString(), replay.getStatus());
        }
        // A new stop of an instance already recorded stopped is a state conflict; the replay above stays
        // answerable because it names the originally accepted submission.
        if ("STOPPED".equals(instance.getStatus())) {
            throw new DomainException(409, "INSTANCE_ALREADY_STOPPED",
                    "The instance is already recorded as stopped.");
        }
        // A runtime stop must be serialized with deploy/rollback on the same registered target, so an
        // instance without a live registered target of this project cannot be stopped through this
        // endpoint at all - the runner's execution lease could never guard it.
        DeploymentTarget target = instance.getTargetId() == null
                ? null
                : targets.findById(instance.getTargetId())
                        .filter(candidate -> candidate.getProjectId().equals(instance.getProjectId()))
                        .orElse(null);
        if (target == null) {
            throw new DomainException(409, "INSTANCE_NOT_STOPPABLE",
                    "The instance is not bound to a registered target of this project.");
        }
        // Only a new submission is refused while the target is busy; an idempotent replay is answered above.
        // The execution lease covers a runner holding (or having frozen) the target, and the deployment
        // check covers the window between enqueue and the runner taking that lease - the stop is refused
        // there rather than racing an in-flight switchover.
        if (target.getActiveJobId() != null
                || deployments.countActiveByTarget(instance.getProjectId(), target.getId()) > 0) {
            throw new DomainException(409, "TARGET_BUSY",
                    "The target already has an execution in progress.");
        }
        Project project = projects.findById(instance.getProjectId()).orElseThrow();
        ExecutionJob job = jobs.saveAndFlush(ExecutionJob.stopJob(instance.getProjectId(), project.getRootId(),
                target.getId(), payload, actorId, idempotencyKey, requestHash, traceId));
        audit.record(actorId, instance.getProjectId(), "STOP_QUEUE", "INSTANCE", instance.getId().toString(),
                "SUCCESS", "Queued a runtime stop for the instance.", traceId);
        return new TaskAccepted(job.getId().toString(), job.getStatus());
    }

    /** The exact instance to stop, frozen at enqueue time; the payload carries no caller input. */
    private String payload(ServiceInstance instance) {
        ObjectNode payload = json.createObjectNode();
        payload.put("instanceId", instance.getId().toString());
        return payload.toString();
    }

    public record TaskAccepted(String jobId, String status) {
    }
}
