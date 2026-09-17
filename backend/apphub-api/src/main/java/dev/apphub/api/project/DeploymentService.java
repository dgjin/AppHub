package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAccess;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.config.ConfigVersion;
import dev.apphub.core.config.ConfigVersionRepository;
import dev.apphub.core.config.ConfigVersionSecretRefRepository;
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
import dev.apphub.core.release.ReleaseRepository;
import dev.apphub.core.script.ProjectScript;
import dev.apphub.core.script.ProjectScriptRepository;
import dev.apphub.core.script.ScriptVersion;
import dev.apphub.core.script.ScriptVersionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Queues one version-pinned deployment. The request names a target, an artifact label and a configuration
 * version only: the approved build/start script versions, the target settings (including the artifact
 * path) and the configuration are pinned on the job in the enqueue transaction, so a later registry or
 * script edit cannot change what the runner builds. Nothing here touches a running instance, and a 202
 * means a queued task, never a deployment or health success.
 */
@Service
public class DeploymentService {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_.-]*)}");

    private final DeploymentTargetRepository targets;
    private final ReleaseRepository releases;
    private final ScriptVersionRepository scriptVersions;
    private final ProjectScriptRepository scripts;
    private final ConfigVersionRepository configVersions;
    private final ConfigVersionSecretRefRepository secretRefs;
    private final ExecutionJobRepository jobs;
    private final DeploymentRepository deployments;
    private final ProjectRepository projects;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final ObjectMapper json;

    public DeploymentService(DeploymentTargetRepository targets, ReleaseRepository releases,
                             ScriptVersionRepository scriptVersions, ProjectScriptRepository scripts,
                             ConfigVersionRepository configVersions, ConfigVersionSecretRefRepository secretRefs,
                             ExecutionJobRepository jobs, DeploymentRepository deployments,
                             ProjectRepository projects, ProjectAuthorizationService authorization,
                             ActorService actors, AuditService audit, ObjectMapper json) {
        this.targets = targets;
        this.releases = releases;
        this.scriptVersions = scriptVersions;
        this.scripts = scripts;
        this.configVersions = configVersions;
        this.secretRefs = secretRefs;
        this.jobs = jobs;
        this.deployments = deployments;
        this.projects = projects;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskAccepted deploy(long projectId, JsonNode body, long expectedTargetVersion, String idempotencyKey,
                               String traceId) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters of A-Z, a-z, 0-9, dot, underscore, colon or dash.");
        }
        Long actorId = actors.currentUserId();
        ProjectAccess access = authorization.require(actorId, projectId, ProjectAction.EDIT);
        DeployRequestPolicy.Parsed request = DeployRequestPolicy.parse(body);
        // The row lock is held for the rest of this transaction, so the busy check below and the enqueue it
        // guards are one atomic decision per target.
        DeploymentTarget target = targets.findLockedById(request.targetId())
                .filter(candidate -> candidate.getProjectId().equals(projectId))
                .orElseThrow(() -> new DomainException(404, "TARGET_NOT_FOUND",
                        "The deployment target was not found."));
        // Deploying to production needs its own capability; the environment is read from the stored target.
        access.require("PRODUCTION".equals(target.getEnvironment())
                ? ProjectAction.DEPLOY_PROD : ProjectAction.DEPLOY_NONPROD);
        if (target.getVersion() != expectedTargetVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The target changed; reload it before deploying.");
        }
        // The reserved container driver is refused here as well, not only in the registry editor.
        if (!"LOCAL_PROCESS".equals(target.getDriver())) {
            throw new DomainException(400, "UNSUPPORTED_DRIVER",
                    "The CONTAINER driver is reserved and is not supported in this release.");
        }
        // A version label is immutable per target: the first release to claim it is the only one.
        if (releases.findByTargetIdAndVersionLabel(target.getId(), request.version()).isPresent()) {
            throw new DomainException(409, "RELEASE_EXISTS",
                    "A release with this version label already exists for the target.");
        }
        ScriptVersion build = requireDeployable(projectId, target.getBuildScriptVersionId(), "COMMAND", "build");
        ScriptVersion start = requireDeployable(projectId, target.getStartScriptVersionId(), "SERVICE", "start");
        ConfigVersion config = requireConfig(projectId, request.configVersionId(), access);
        ArrayNode argv = bindArgv(build);
        String payload = payload(target, request.version(), build, config, argv);
        String requestHash = RootPathPolicy.sha256(payload + "|" + idempotencyKey + "|" + actorId);

        Optional<ExecutionJob> existing = jobs.findByRequestedByAndIdempotencyScopeAndTypeAndIdempotencyKey(
                actorId, "project:" + projectId, "DEPLOY", idempotencyKey);
        if (existing.isPresent()) {
            ExecutionJob replay = existing.get();
            if (!replay.getRequestHash().equals(requestHash)) {
                throw new DomainException(409, "IDEMPOTENCY_KEY_REUSED",
                        "The idempotency key was already used for a different request.");
            }
            return new TaskAccepted(replay.getId().toString(), replay.getStatus());
        }
        // Only a new submission is refused while the target is busy; an idempotent replay is answered above.
        // The execution lease covers a runner holding (or having frozen) the target, and the deployment check
        // covers the window between enqueue and the runner taking that lease.
        if (target.getActiveJobId() != null || deployments.countActiveByTarget(projectId, target.getId()) > 0) {
            throw new DomainException(409, "TARGET_BUSY",
                    "The target already has a deployment in progress.");
        }
        Project project = projects.findById(projectId).orElseThrow();
        ExecutionJob job = jobs.saveAndFlush(ExecutionJob.deployJob(projectId, project.getRootId(), target.getId(),
                build.getId(), start.getId(), config.getId(), payload, actorId, idempotencyKey, requestHash,
                traceId));
        // The deployment row is appended in the same transaction, so a queued job always has its record.
        deployments.saveAndFlush(new Deployment(projectId, target.getId(), job.getId(), config.getId(), "DEPLOY",
                actorId));
        audit.record(actorId, projectId, "DEPLOY_QUEUE", "TARGET", target.getId().toString(), "SUCCESS",
                "Queued version " + request.version() + " for the " + target.getEnvironment() + " target.",
                traceId);
        return new TaskAccepted(job.getId().toString(), job.getStatus());
    }

    /**
     * A target pins one approved version: same project, right kind, DEPLOY category and still runnable.
     * The immutable version itself is the approval, not the mutable current head pointer.
     */
    private ScriptVersion requireDeployable(long projectId, long versionId, String expectedKind, String role) {
        ScriptVersion version = scriptVersions.findByProjectIdAndId(projectId, versionId)
                .orElseThrow(() -> new DomainException(404, "SCRIPT_VERSION_NOT_FOUND",
                        "The " + role + " script version does not belong to this project."));
        ProjectScript script = scripts.findById(version.getScriptId())
                .filter(candidate -> candidate.getProjectId().equals(projectId))
                .orElseThrow(() -> new DomainException(404, "SCRIPT_VERSION_NOT_FOUND",
                        "The " + role + " script version does not belong to this project."));
        if (script.isArchived() || !script.isEnabled()) {
            throw new DomainException(409, "SCRIPT_UNAVAILABLE",
                    "The " + role + " script is disabled or archived and cannot be used.");
        }
        if (!expectedKind.equals(version.getKind())) {
            throw new DomainException(409, "SCRIPT_KIND_MISMATCH",
                    "The " + role + " script version must be a " + expectedKind + " definition.");
        }
        if (!"DEPLOY".equals(version.getSensitiveCategory())) {
            throw new DomainException(409, "SCRIPT_CATEGORY_FORBIDDEN",
                    "The " + role + " script version must be a DEPLOY definition.");
        }
        return version;
    }

    /** The pinned configuration must belong to the project, and referencing secrets needs SECRET_USE. */
    private ConfigVersion requireConfig(long projectId, long configVersionId, ProjectAccess access) {
        ConfigVersion version = configVersions.findById(configVersionId)
                .filter(candidate -> candidate.getProjectId().equals(projectId))
                .orElseThrow(() -> new DomainException(404, "CONFIG_VERSION_NOT_FOUND",
                        "The configuration version does not belong to this project."));
        List<?> references = secretRefs.findByProjectIdAndConfigVersionId(projectId, version.getId());
        if (!references.isEmpty() && !access.allows(ProjectAction.USE_SECRET)) {
            throw new DomainException(403, "FORBIDDEN",
                    "The pinned configuration references secrets, which requires SECRET_USE.");
        }
        return version;
    }

    /**
     * Binds the stored argv template with no parameters: an element that contains a placeholder is omitted,
     * exactly as an omitted optional parameter binds, and each remaining element stays one argv entry.
     */
    private ArrayNode bindArgv(ScriptVersion build) {
        JsonNode template = json.readTree(build.getArgsTemplate());
        ArrayNode argv = json.createArrayNode();
        for (JsonNode element : template) {
            String raw = element.asText();
            if (PLACEHOLDER.matcher(raw).find()) {
                continue;
            }
            argv.add(raw);
        }
        return argv;
    }

    /** Everything the runner will use, frozen here: the label, the artifact path and the build invocation. */
    private String payload(DeploymentTarget target, String version, ScriptVersion build, ConfigVersion config,
                           ArrayNode argv) {
        ObjectNode payload = json.createObjectNode();
        payload.put("targetId", target.getId().toString());
        payload.put("version", version);
        payload.put("artifactPath", target.getArtifactPath());
        payload.put("buildScriptVersionId", build.getId().toString());
        payload.put("executable", build.getExecutable());
        payload.put("cwdRelativePath", build.getCwdRelativePath());
        payload.put("timeoutSeconds", build.getTimeoutSeconds());
        payload.set("argv", argv);
        payload.put("configVersionId", config.getId().toString());
        return payload.toString();
    }

    public record TaskAccepted(String jobId, String status) {
    }
}
