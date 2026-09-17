package dev.apphub.api.execution;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.ExecutionJob;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.execution.ServiceInstance;
import dev.apphub.core.execution.ServiceInstanceRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Read access to managed instance observations. Desired state, observed lifecycle and health stay separate
 * columns; stale probe evidence degrades to UNKNOWN instead of keeping a UP/DOWN claim, and execution
 * tokens, process identities and host boot identifiers never leave this layer.
 */
@Service
public class InstanceQueryService {
    private static final int MAX_PAGE_SIZE = 100;

    private final ServiceInstanceRepository instances;
    private final ExecutionJobRepository jobs;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final HealthProperties health;

    public InstanceQueryService(ServiceInstanceRepository instances, ExecutionJobRepository jobs,
                                ProjectAuthorizationService authorization, ActorService actors,
                                HealthProperties health) {
        this.instances = instances;
        this.jobs = jobs;
        this.authorization = authorization;
        this.actors = actors;
        this.health = health;
    }

    @Transactional(readOnly = true)
    public InstancesPage list(long projectId, int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new DomainException(400, "INVALID_REQUEST", "Invalid pagination parameters.");
        }
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.VIEW);
        Page<ServiceInstance> window = instances.findByProjectIdOrderByIdDesc(projectId, PageRequest.of(page, size));
        Set<Long> jobIds = window.getContent().stream().map(ServiceInstance::getJobId).collect(Collectors.toSet());
        Map<Long, Long> requestedBy = jobs.findAllById(jobIds).stream()
                .collect(Collectors.toMap(ExecutionJob::getId, ExecutionJob::getRequestedBy));
        Instant now = Instant.now();
        List<InstanceView> items = window.getContent().stream()
                .map(instance -> view(instance, requestedBy.get(instance.getJobId()), now))
                .toList();
        return new InstancesPage(items, page, size, window.getTotalElements());
    }

    private InstanceView view(ServiceInstance instance, Long startedBy, Instant now) {
        return new InstanceView(instance.getId().toString(), instance.getProjectId().toString(),
                instance.getTargetId() == null ? null : instance.getTargetId().toString(),
                instance.getJobId().toString(), startedBy == null ? null : startedBy.toString(),
                instance.getStatus(), instance.getDesiredState(), instance.getProcessStartedAt(),
                instance.getPort(), instance.getObservedAt(), healthOf(instance, now), instance.getVersion());
    }

    /** Only real recent measurement keeps a UP/DOWN claim; stale evidence is presented as UNKNOWN. */
    private HealthView healthOf(ServiceInstance instance, Instant now) {
        Instant checkedAt = instance.getHealthCheckedAt();
        String status = instance.getHealthStatus();
        if (checkedAt != null && checkedAt.plusSeconds(health.staleAfterSeconds()).isBefore(now)) {
            status = "UNKNOWN";
        }
        return new HealthView(status, checkedAt, instance.getHealthLatencyMs(), instance.getHealthErrorCode());
    }

    public record InstancesPage(List<InstanceView> items, int page, int size, long total) {
    }

    public record InstanceView(String instanceId, String projectId, String targetId, String jobId, String startedBy,
                               String status, String desiredState, Instant startedAt, Integer port,
                               Instant lastObservedAt, HealthView health, long version) {
    }

    public record HealthView(String status, Instant checkedAt, Long latencyMs, String errorCode) {
    }
}
