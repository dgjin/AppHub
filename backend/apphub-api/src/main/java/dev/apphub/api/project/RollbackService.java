package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAccess;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.config.ConfigVersionSecretRef;
import dev.apphub.core.config.ConfigVersionSecretRefRepository;
import dev.apphub.core.config.SecretVersion;
import dev.apphub.core.config.SecretVersionRepository;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.DeploymentTarget;
import dev.apphub.core.execution.DeploymentTargetRepository;
import dev.apphub.core.execution.ExecutionJob;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.RootPathPolicy;
import dev.apphub.core.release.Deployment;
import dev.apphub.core.release.DeploymentRepository;
import dev.apphub.core.release.Release;
import dev.apphub.core.release.ReleaseRepository;
import dev.apphub.core.secret.SecretStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Queues one rollback to an exact verified release. The request names only the release: its pinned build,
 * start and configuration versions - and the configuration's exact secret versions - are re-read from the
 * release row, so nothing is rebuilt and nothing silently resolves to a newer version. The submission is
 * refused when the release is legacy-unverified, when a pinned secret version is missing or cannot be
 * decrypted, when the caller lacks the environment capability or SECRET_USE, and while the target is busy.
 * A 202 is a queued task, never a rollback or health success.
 */
@Service
public class RollbackService {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private final DeploymentTargetRepository targets;
    private final ReleaseRepository releases;
    private final ConfigVersionSecretRefRepository secretRefs;
    private final SecretVersionRepository secretVersions;
    private final SecretStore secretStore;
    private final ExecutionJobRepository jobs;
    private final DeploymentRepository deployments;
    private final ProjectRepository projects;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final ObjectMapper json;

    public RollbackService(DeploymentTargetRepository targets, ReleaseRepository releases,
                           ConfigVersionSecretRefRepository secretRefs, SecretVersionRepository secretVersions,
                           SecretStore secretStore, ExecutionJobRepository jobs, DeploymentRepository deployments,
                           ProjectRepository projects, ProjectAuthorizationService authorization, ActorService actors,
                           AuditService audit, ObjectMapper json) {
        this.targets = targets;
        this.releases = releases;
        this.secretRefs = secretRefs;
        this.secretVersions = secretVersions;
        this.secretStore = secretStore;
        this.jobs = jobs;
        this.deployments = deployments;
        this.projects = projects;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskAccepted rollback(long targetId, JsonNode body, long expectedTargetVersion, String idempotencyKey,
                                 String traceId) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters of A-Z, a-z, 0-9, dot, underscore, colon or dash.");
        }
        Long actorId = actors.currentUserId();
        // The row lock is held for the rest of this transaction, so the busy check below and the enqueue it
        // guards are one atomic decision per target.
        DeploymentTarget target = targets.findLockedById(targetId)
                .orElseThrow(() -> new DomainException(404, "TARGET_NOT_FOUND",
                        "The deployment target was not found."));
        ProjectAccess access = authorization.require(actorId, target.getProjectId(), ProjectAction.EDIT);
        RollbackRequestPolicy.Parsed request = RollbackRequestPolicy.parse(body);
        // Restoring a production target needs its own capability; the environment is read from the stored row.
        access.require("PRODUCTION".equals(target.getEnvironment())
                ? ProjectAction.DEPLOY_PROD : ProjectAction.DEPLOY_NONPROD);
        if (target.getVersion() != expectedTargetVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The target changed; reload it before rolling back.");
        }
        if (!"LOCAL_PROCESS".equals(target.getDriver())) {
            throw new DomainException(400, "UNSUPPORTED_DRIVER",
                    "The CONTAINER driver is reserved and is not supported in this release.");
        }
        // The release must belong to this very target of this project; a foreign or unknown one is concealed.
        Release release = releases.findByProjectIdAndTargetIdAndId(target.getProjectId(), target.getId(),
                        request.releaseId())
                .orElseThrow(() -> new DomainException(404, "RELEASE_NOT_FOUND",
                        "The release was not found for this target."));
        if (!release.isVerified()) {
            throw new DomainException(409, "RELEASE_UNVERIFIED",
                    "The release is unverified history (legacy-unverified) and cannot be restored.");
        }
        requireUsableSecrets(target.getProjectId(), release, access);
        String payload = payload(target, release);
        String requestHash = RootPathPolicy.sha256(payload + "|" + idempotencyKey + "|" + actorId);

        Optional<ExecutionJob> existing = jobs.findByRequestedByAndIdempotencyScopeAndTypeAndIdempotencyKey(
                actorId, "project:" + target.getProjectId(), "ROLLBACK", idempotencyKey);
        if (existing.isPresent()) {
            ExecutionJob replay = existing.get();
            if (!replay.getRequestHash().equals(requestHash)) {
                throw new DomainException(409, "IDEMPOTENCY_KEY_REUSED",
                        "The idempotency key was already used for a different request.");
            }
            return new TaskAccepted(replay.getId().toString(), replay.getStatus());
        }
        // Only a new submission is refused while the target is busy; an idempotent replay is answered above.
        if (target.getActiveJobId() != null
                || deployments.countActiveByTarget(target.getProjectId(), target.getId()) > 0) {
            throw new DomainException(409, "TARGET_BUSY",
                    "The target already has a deployment in progress.");
        }
        Project project = projects.findById(target.getProjectId()).orElseThrow();
        // The job pins the release's own build/start/config versions: a later registry or secret change
        // cannot alter what this rollback restores.
        ExecutionJob job = jobs.saveAndFlush(ExecutionJob.rollbackJob(target.getProjectId(), project.getRootId(),
                target.getId(), release.getBuildScriptVersionId(), release.getStartScriptVersionId(),
                release.getConfigVersionId(), payload, actorId, idempotencyKey, requestHash, traceId));
        // The deployment row is appended in the same transaction with the release's exact configuration.
        deployments.saveAndFlush(new Deployment(target.getProjectId(), target.getId(), job.getId(),
                release.getConfigVersionId(), "ROLLBACK", actorId));
        audit.record(actorId, target.getProjectId(), "ROLLBACK_QUEUE", "TARGET", target.getId().toString(),
                "SUCCESS", "Queued rollback to version " + release.getVersionLabel() + " for the "
                        + target.getEnvironment() + " target.", traceId);
        return new TaskAccepted(job.getId().toString(), job.getStatus());
    }

    /**
     * The release's pinned configuration is the authority: referencing any secret demands SECRET_USE, and
     * every referenced secret version must still be readable with its exact pinned material. A missing or
     * undecryptable key refuses the rollback instead of substituting the latest value.
     */
    private void requireUsableSecrets(long projectId, Release release, ProjectAccess access) {
        List<ConfigVersionSecretRef> references = secretRefs.findByProjectIdAndConfigVersionId(projectId,
                release.getConfigVersionId());
        if (references.isEmpty()) {
            return;
        }
        if (!access.allows(ProjectAction.USE_SECRET)) {
            throw new DomainException(403, "FORBIDDEN",
                    "The release configuration references secrets, which requires SECRET_USE.");
        }
        for (ConfigVersionSecretRef reference : references) {
            SecretVersion version = secretVersions.findByProjectIdAndSecretIdAndId(projectId,
                            reference.getSecretId(), reference.getSecretVersionId())
                    .orElseThrow(RollbackService::unavailableSecret);
            char[] value;
            try {
                value = secretStore.load(version.getStorageKey(), projectId, reference.getSecretId(),
                        version.getVersionNo());
            } catch (DomainException unusable) {
                throw unavailableSecret();
            }
            java.util.Arrays.fill(value, '\0');
        }
    }

    private static DomainException unavailableSecret() {
        return new DomainException(409, "SECRET_VERSION_UNAVAILABLE",
                "A secret version pinned by the release is missing or cannot be decrypted; the rollback is refused.");
    }

    /** Everything the runner needs, frozen here: the exact release and its label, nothing caller-typed. */
    private String payload(DeploymentTarget target, Release release) {
        ObjectNode payload = json.createObjectNode();
        payload.put("targetId", target.getId().toString());
        payload.put("releaseId", release.getId().toString());
        payload.put("version", release.getVersionLabel());
        return payload.toString();
    }

    public record TaskAccepted(String jobId, String status) {
    }
}
