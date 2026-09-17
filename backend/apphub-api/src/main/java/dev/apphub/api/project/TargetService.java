package dev.apphub.api.project;

import dev.apphub.api.execution.HealthProperties;
import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.DeploymentTarget;
import dev.apphub.core.execution.DeploymentTargetRepository;
import dev.apphub.core.execution.Environment;
import dev.apphub.core.execution.ServiceInstanceRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.script.ProjectScript;
import dev.apphub.core.script.ProjectScriptRepository;
import dev.apphub.core.script.ScriptVersion;
import dev.apphub.core.script.ScriptVersionRepository;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The controlled deployment target registry, edited as one collection under the project aggregate
 * version. Targets pin immutable approved build/start script versions, so free-form command text and
 * the reserved container driver can never enter the registry, and a removal can never act as an
 * implicit stop or delete of active or historically referenced work.
 */
@Service
public class TargetService {
    private static final List<String> REFERENCE_TABLES =
            List.of("releases", "deployments", "service_instances", "execution_jobs");

    private final DeploymentTargetRepository targets;
    private final ScriptVersionRepository versions;
    private final ProjectScriptRepository scripts;
    private final ProjectRepository projects;
    private final ServiceInstanceRepository instances;
    private final HealthProperties healthProperties;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    public TargetService(DeploymentTargetRepository targets, ScriptVersionRepository versions,
                         ProjectScriptRepository scripts, ProjectRepository projects,
                         ServiceInstanceRepository instances, HealthProperties healthProperties,
                         ProjectAuthorizationService authorization, ActorService actors, AuditService audit,
                         JdbcTemplate jdbc, EntityManager entityManager) {
        this.targets = targets;
        this.versions = versions;
        this.scripts = scripts;
        this.projects = projects;
        this.instances = instances;
        this.healthProperties = healthProperties;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
    }

    @Transactional(readOnly = true)
    public TargetList list(long projectId) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.VIEW);
        return view(requireProject(projectId).getVersion(), targets.findByProjectIdOrderByIdAsc(projectId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TargetList replace(long projectId, JsonNode body, long expectedVersion, String traceId) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.EDIT);
        Project project = requireProject(projectId);
        if (project.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The target registry changed; reload it before saving.");
        }
        Long actorId = actors.currentUserId();
        List<TargetSettingsPolicy.Parsed> requested = TargetSettingsPolicy.parse(body);
        Map<Long, DeploymentTarget> existing = new HashMap<>();
        for (DeploymentTarget target : targets.findByProjectIdOrderByIdAsc(projectId)) {
            existing.put(target.getId(), target);
        }

        // Resolve every identity and reference first: a rejected request must not remove or change rows.
        List<Planned> planned = new ArrayList<>();
        Set<Long> kept = new HashSet<>();
        Set<String> environments = new HashSet<>();
        for (TargetSettingsPolicy.Parsed settings : requested) {
            if (!environments.add(settings.environment().name())) {
                throw new DomainException(400, "INVALID_REQUEST", "Each environment may appear at most once.");
            }
            DeploymentTarget current = null;
            if (settings.id() != null) {
                current = existing.get(settings.id());
                if (current == null) {
                    throw new DomainException(404, "TARGET_NOT_FOUND",
                            "The target does not exist in this project.");
                }
                if (!current.getEnvironment().equals(settings.environment().name())) {
                    throw new DomainException(409, "STATE_CONFLICT",
                            "An existing target cannot change its environment.");
                }
                kept.add(settings.id());
            }
            ScriptVersion build = requireApprovedVersion(projectId, settings.buildScriptVersionId(), "COMMAND", "build");
            ScriptVersion start = requireApprovedVersion(projectId, settings.startScriptVersionId(), "SERVICE", "start");
            planned.add(new Planned(current, settings, build, start));
        }

        // Deletions run and flush first so a replacement may reuse the environment it removes.
        for (DeploymentTarget target : existing.values()) {
            if (!kept.contains(target.getId())) {
                requireRemovable(target);
                targets.delete(target);
                audit.record(actorId, projectId, "TARGET_DELETE", "TARGET", target.getId().toString(), "SUCCESS",
                        "Removed the " + target.getEnvironment() + " target.", traceId);
            }
        }
        targets.flush();

        for (Planned item : planned) {
            if (item.current() == null) {
                DeploymentTarget created = targets.saveAndFlush(new DeploymentTarget(projectId,
                        item.settings().environment().name(), item.settings().driver().name(), item.build().getId(),
                        item.start().getId(), item.settings().artifactPath(), item.settings().port(),
                        item.settings().healthPath(), item.settings().healthTimeoutSeconds()));
                audit.record(actorId, projectId, "TARGET_CREATE", "TARGET", created.getId().toString(), "SUCCESS",
                        "Registered the " + created.getEnvironment() + " target.", traceId);
            } else if (apply(item)) {
                targets.saveAndFlush(item.current());
                audit.record(actorId, projectId, "TARGET_UPDATE", "TARGET", item.current().getId().toString(),
                        "SUCCESS", "Updated the " + item.current().getEnvironment() + " target.", traceId);
            }
        }

        bumpRegistryVersion(projectId, expectedVersion);
        entityManager.clear();
        return view(expectedVersion + 1, targets.findByProjectIdOrderByIdAsc(projectId));
    }

    /** Applies one accepted target in place; returns whether anything actually changed. */
    private boolean apply(Planned item) {
        DeploymentTarget target = item.current();
        TargetSettingsPolicy.Parsed settings = item.settings();
        boolean changed = false;
        if (!settings.driver().name().equals(target.getDriver())) {
            target.setDriver(settings.driver().name());
            changed = true;
        }
        if (!Objects.equals(item.build().getId(), target.getBuildScriptVersionId())) {
            target.setBuildScriptVersionId(item.build().getId());
            changed = true;
        }
        if (!Objects.equals(item.start().getId(), target.getStartScriptVersionId())) {
            target.setStartScriptVersionId(item.start().getId());
            changed = true;
        }
        if (!settings.artifactPath().equals(target.getArtifactPath())) {
            target.setArtifactPath(settings.artifactPath());
            changed = true;
        }
        if (settings.port() != target.getPort()) {
            target.setPort(settings.port());
            changed = true;
        }
        if (!settings.healthPath().equals(target.getHealthPath())) {
            target.setHealthPath(settings.healthPath());
            changed = true;
        }
        if (settings.healthTimeoutSeconds() != target.getHealthTimeoutSeconds()) {
            target.setHealthTimeoutSeconds(settings.healthTimeoutSeconds());
            changed = true;
        }
        return changed;
    }

    /**
     * A target pins one approved version: same project, right kind, DEPLOY category and still runnable.
     * The immutable version itself is the approval, not the mutable current head pointer.
     */
    private ScriptVersion requireApprovedVersion(long projectId, long versionId, String expectedKind, String role) {
        ScriptVersion version = versions.findByProjectIdAndId(projectId, versionId)
                .orElseThrow(() -> new DomainException(404, "SCRIPT_VERSION_NOT_FOUND",
                        "The " + role + " script version does not belong to this project."));
        ProjectScript script = scripts.findById(version.getScriptId())
                .filter(candidate -> candidate.getProjectId().equals(projectId))
                .orElseThrow(() -> new DomainException(404, "SCRIPT_VERSION_NOT_FOUND",
                        "The " + role + " script version does not belong to this project."));
        if (script.isArchived() || !script.isEnabled()) {
            throw new DomainException(409, "SCRIPT_UNAVAILABLE",
                    "The " + role + " script is disabled or archived and cannot be referenced.");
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

    /** Removal never stops or deletes anything implicitly, so active or referenced targets stay put. */
    private void requireRemovable(DeploymentTarget target) {
        if (target.getActiveReleaseId() != null || target.getActiveJobId() != null) {
            throw new DomainException(409, "TARGET_IN_USE",
                    "The target is active; removal cannot stop or delete anything implicitly.");
        }
        for (String table : REFERENCE_TABLES) {
            Integer references = jdbc.queryForObject("SELECT COUNT(*) FROM " + table
                    + " WHERE project_id = ? AND target_id = ?", Integer.class, target.getProjectId(),
                    target.getId());
            if (references != null && references > 0) {
                throw new DomainException(409, "TARGET_IN_USE",
                        "The target is referenced by history and cannot be removed.");
            }
        }
    }

    private void bumpRegistryVersion(long projectId, long expectedVersion) {
        int updated = jdbc.update("UPDATE projects SET version = version + 1 WHERE id = ? AND version = ?",
                projectId, expectedVersion);
        if (updated != 1) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The target registry changed; reload it before saving.");
        }
    }

    private Project requireProject(long projectId) {
        return projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
    }

    private TargetList view(long registryVersion, List<DeploymentTarget> found) {
        List<TargetView> items = found.stream()
                .sorted(Comparator.comparingInt((DeploymentTarget target) -> environmentOrder(target.getEnvironment()))
                        .thenComparing(DeploymentTarget::getId))
                .map(this::targetView)
                .toList();
        return new TargetList(items, registryVersion);
    }

    private static int environmentOrder(String environment) {
        return Environment.fromApiValue(environment).map(Enum::ordinal).orElse(Integer.MAX_VALUE);
    }

    private TargetView targetView(DeploymentTarget target) {
        long version = target.getVersion();
        return new TargetView(target.getId().toString(), target.getProjectId().toString(), target.getEnvironment(),
                target.getDriver(), target.getBuildScriptVersionId().toString(),
                target.getStartScriptVersionId().toString(), target.getArtifactPath(), target.getPort(),
                target.getHealthPath(), target.getHealthTimeoutSeconds(), version, EntityTags.format(version),
                target.getActiveReleaseId() == null ? null : target.getActiveReleaseId().toString(),
                healthOf(target));
    }

    /**
     * The target surfaces the newest real probe observation instead of inferring a state from config or
     * spawn; a stale measurement and an unobserved target both read as UNKNOWN.
     */
    private Health healthOf(DeploymentTarget target) {
        return instances.findFirstByProjectIdAndTargetIdAndHealthCheckedAtNotNullOrderByHealthCheckedAtDescIdDesc(
                        target.getProjectId(), target.getId())
                .map(instance -> {
                    Instant checkedAt = instance.getHealthCheckedAt();
                    String status = checkedAt.plusSeconds(healthProperties.staleAfterSeconds()).isBefore(Instant.now())
                            ? "UNKNOWN" : instance.getHealthStatus();
                    return new Health(status, checkedAt, instance.getHealthLatencyMs(),
                            instance.getHealthErrorCode());
                })
                .orElse(new Health("UNKNOWN", null, null, null));
    }

    public record Health(String status, Instant checkedAt, Long latencyMs, String errorCode) {
    }

    public record TargetView(String id, String projectId, String environment, String driver,
                             String buildScriptVersionId, String startScriptVersionId, String artifactPath,
                             int port, String healthPath, int healthTimeoutSeconds, long version, String etag,
                             String activeReleaseId, Health health) {
    }

    public record TargetList(List<TargetView> items, long version) {
    }

    private record Planned(DeploymentTarget current, TargetSettingsPolicy.Parsed settings, ScriptVersion build,
                           ScriptVersion start) {
    }
}
