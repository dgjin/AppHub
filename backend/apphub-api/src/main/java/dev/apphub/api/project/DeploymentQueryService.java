package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.release.Deployment;
import dev.apphub.core.release.DeploymentRepository;
import dev.apphub.core.release.Release;
import dev.apphub.core.release.ReleaseRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Read access to the append-only deployment log. The stored execution status is reported as it is; it says
 * nothing about current health, and a queued or running attempt is never presented as a success. Every row in
 * this table is native work with a pinned configuration; legacy-unverified history lives only in archive
 * records and is not restorable, so no legacy provenance is fabricated here.
 */
@Service
public class DeploymentQueryService {
    private static final int MAX_PAGE_SIZE = 100;

    private final DeploymentRepository deployments;
    private final ReleaseRepository releases;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;

    public DeploymentQueryService(DeploymentRepository deployments, ReleaseRepository releases,
                                  ProjectAuthorizationService authorization, ActorService actors) {
        this.deployments = deployments;
        this.releases = releases;
        this.authorization = authorization;
        this.actors = actors;
    }

    @Transactional(readOnly = true)
    public DeploymentPage list(long projectId, Long targetId, int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new DomainException(400, "INVALID_REQUEST", "Invalid pagination parameters.");
        }
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.VIEW);
        Page<Deployment> window = targetId == null
                ? deployments.findByProjectIdOrderByIdDesc(projectId, PageRequest.of(page, size))
                : deployments.findByProjectIdAndTargetIdOrderByIdDesc(projectId, targetId, PageRequest.of(page, size));
        Set<Long> releaseIds = window.getContent().stream().map(Deployment::getReleaseId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, Release> byId = releases.findAllById(releaseIds).stream()
                .collect(Collectors.toMap(Release::getId, release -> release));
        List<DeploymentView> items = window.getContent().stream()
                .map(deployment -> view(deployment, byId.get(deployment.getReleaseId())))
                .toList();
        return new DeploymentPage(items, page, size, window.getTotalElements());
    }

    /**
     * The release is embedded as the immutable record it is; its digest is rendered with the API prefix while
     * the stored column stays raw lowercase hex. Previous-release linkage stays internal: rollback history is
     * read from the appended rows, not from a mutable pointer.
     */
    private static DeploymentView view(Deployment deployment, Release release) {
        return new DeploymentView(Long.toString(deployment.getId()),
                Long.toString(deployment.getProjectId()), Long.toString(deployment.getTargetId()),
                id(deployment.getJobId()), id(deployment.getServiceInstanceId()),
                id(deployment.getReleaseId()), release == null ? null : releaseView(release),
                id(deployment.getConfigVersionId()), deployment.getStatus(), deployment.getOperation(),
                "native", Long.toString(deployment.getRequestedBy()), deployment.getCreatedAt(),
                deployment.getFinishedAt(), deployment.getErrorCode());
    }

    private static ReleaseView releaseView(Release release) {
        return new ReleaseView(Long.toString(release.getId()), Long.toString(release.getProjectId()),
                Long.toString(release.getTargetId()), release.getVersionLabel(), release.getSourceRevision(),
                "sha256:" + release.getArtifactDigest(), Long.toString(release.getBuildScriptVersionId()),
                Long.toString(release.getStartScriptVersionId()), Long.toString(release.getConfigVersionId()),
                release.getCreatedAt(), release.isVerified());
    }

    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    public record DeploymentPage(List<DeploymentView> items, int page, int size, long total) {
    }

    public record DeploymentView(String id, String projectId, String targetId, String jobId,
                                 String serviceInstanceId, String releaseId, ReleaseView release,
                                 String configVersionId, String status, String operation, String provenance,
                                 String requestedBy, Instant createdAt, Instant finishedAt, String errorCode) {
    }

    public record ReleaseView(String id, String projectId, String targetId, String version, String sourceRevision,
                              String artifactDigest, String buildScriptVersionId, String startScriptVersionId,
                              String configVersionId, Instant createdAt, boolean verified) {
    }
}
