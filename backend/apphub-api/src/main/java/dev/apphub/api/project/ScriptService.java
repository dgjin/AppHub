package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.script.ProjectScript;
import dev.apphub.core.script.ProjectScriptRepository;
import dev.apphub.core.script.ScriptVersion;
import dev.apphub.core.script.ScriptVersionRepository;
import jakarta.persistence.EntityManager;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Script identities and their append-only executable versions. A version is never rewritten: a change
 * appends a new version and CAS-updates the pinned head, so queued jobs keep the definition they captured.
 */
@Service
public class ScriptService {
    private static final int MAX_PAGE_SIZE = 100;

    private final ProjectScriptRepository scripts;
    private final ScriptVersionRepository versions;
    private final ExecutionJobRepository jobs;
    private final ProjectRepository projects;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final ObjectMapper json;

    public ScriptService(ProjectScriptRepository scripts, ScriptVersionRepository versions,
                         ExecutionJobRepository jobs, ProjectRepository projects,
                         ProjectAuthorizationService authorization, ActorService actors, AuditService audit,
                         JdbcTemplate jdbc, EntityManager entityManager, ObjectMapper json) {
        this.scripts = scripts;
        this.versions = versions;
        this.jobs = jobs;
        this.projects = projects;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public ScriptsPage list(long projectId, int page, int size) {
        requireVisible(projectId);
        var found = scripts.findByProjectIdOrderByName(projectId);
        int from = Math.min(Math.max(page, 0) * Math.max(size, 1), found.size());
        int to = Math.min(from + Math.max(size, 1), found.size());
        return new ScriptsPage(found.subList(from, to).stream().map(this::view).toList(), page, size, found.size());
    }

    @Transactional(readOnly = true)
    public ProjectQueryService.ScriptView get(long projectId, long scriptId) {
        requireVisible(projectId);
        return view(requireScript(projectId, scriptId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ProjectQueryService.ScriptView create(long projectId, CreateScriptBody body, String traceId) {
        requireVisible(projectId);
        actors.requireAdmin();
        Long actorId = actors.currentUserId();
        ScriptDefinitionPolicy.Validated definition = validate(body.definition());
        if (scripts.findByProjectIdOrderByName(projectId).stream()
                .anyMatch(script -> script.getName().equals(body.name()))) {
            throw new DomainException(409, "SCRIPT_EXISTS", "A script with that name already exists.");
        }
        ProjectScript script = scripts.saveAndFlush(new ProjectScript(projectId, body.name(), body.displayName()));
        // Identity first, then the pinned version, then CAS the head: the database rejects any other order.
        ScriptVersion version = versions.saveAndFlush(new ScriptVersion(projectId, script.getId(), 1,
                definition.executable(), definition.argsTemplate(), definition.parameterSchema(),
                definition.cwdRelativePath(), definition.kind(), definition.sensitiveCategory(),
                definition.timeoutSeconds(), definition.sourceFile(), definition.manifestDigest(),
                "scripts/" + projectId + "/" + script.getId() + "/1.json", actorId));
        pinFirstVersion(script.getId(), version.getId());
        audit.record(actorId, projectId, "SCRIPT_CREATE", "SCRIPT", script.getId().toString(), "SUCCESS",
                "Registered a script identity with its first immutable version.", traceId);
        return view(requireScript(projectId, script.getId()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ProjectQueryService.ScriptView update(long projectId, long scriptId, UpdateScriptBody body,
                                                 long expectedVersion, String traceId) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.EDIT);
        ProjectScript script = requireScript(projectId, scriptId);
        requireVersion(script, expectedVersion);
        Long actorId = actors.currentUserId();
        boolean changesAdminFields = body.name() != null || body.enabled() != null;
        if (changesAdminFields) {
            actors.requireAdmin();
        }
        if (body.name() != null && !body.name().equals(script.getName())) {
            boolean duplicate = scripts.findByProjectIdOrderByName(projectId).stream()
                    .anyMatch(other -> !other.getId().equals(script.getId()) && other.getName().equals(body.name()));
            if (duplicate) {
                throw new DomainException(409, "SCRIPT_EXISTS", "A script with that name already exists.");
            }
        }
        if (body.displayName() != null && body.displayName().isBlank()) {
            throw new DomainException(400, "INVALID_REQUEST", "displayName must not be blank.");
        }
        if (body.enabled() != null) {
            if (body.enabled() && (script.getCurrentVersionId() == null || script.isArchived())) {
                throw new DomainException(409, "SCRIPT_NOT_ENABLEABLE",
                        "An archived script or a script without a version cannot be enabled.");
            }
        }
        List<String> assignments = new ArrayList<>();
        List<Object> parameters = new ArrayList<>();
        if (body.name() != null) {
            assignments.add("name = ?");
            parameters.add(body.name());
        }
        if (body.displayName() != null) {
            assignments.add("display_name = ?");
            parameters.add(body.displayName());
        }
        if (body.enabled() != null) {
            assignments.add("enabled = ?");
            parameters.add(body.enabled());
        }
        if (!assignments.isEmpty()) {
            // One guarded statement so the version always advances and a stale precondition is always caught.
            parameters.add(scriptId);
            parameters.add(expectedVersion);
            int updated = jdbc.update("UPDATE project_scripts SET " + String.join(", ", assignments)
                    + ", version = version + 1 WHERE id = ? AND version = ?", parameters.toArray());
            if (updated != 1) {
                throw new DomainException(412, "PRECONDITION_FAILED",
                        "The script changed; reload it before updating.");
            }
            entityManager.clear();
        }
        audit.record(actorId, projectId, "SCRIPT_UPDATE", "SCRIPT", Long.toString(scriptId), "SUCCESS",
                "Updated script metadata.", traceId);
        return view(requireScript(projectId, scriptId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void archive(long projectId, long scriptId, long expectedVersion, String traceId) {
        requireVisible(projectId);
        actors.requireAdmin();
        ProjectScript script = requireScript(projectId, scriptId);
        requireVersion(script, expectedVersion);
        if (jobs.countActiveForScript(projectId, scriptId) > 0) {
            throw new DomainException(409, "SCRIPT_BUSY", "Active jobs must finish before the script is archived.");
        }
        if (script.isArchived()) {
            return;
        }
        // Archival is a mutation too, so it advances the aggregate version under the same precondition.
        int updated = jdbc.update("""
                UPDATE project_scripts SET archived = b'1', enabled = b'0', version = version + 1
                WHERE id = ? AND version = ?
                """, scriptId, expectedVersion);
        if (updated != 1) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The script changed; reload it before archiving.");
        }
        entityManager.clear();
        audit.record(actors.currentUserId(), projectId, "SCRIPT_ARCHIVE", "SCRIPT", Long.toString(scriptId),
                "SUCCESS", "Archived the script; versions are retained.", traceId);
    }

    @Transactional(readOnly = true)
    public ScriptVersionPage listVersions(long projectId, long scriptId, int page, int size) {
        requireVisible(projectId);
        requireScript(projectId, scriptId);
        List<ScriptVersion> found = versions.findByProjectIdAndScriptIdOrderByVersionNoDesc(projectId, scriptId);
        int from = Math.min(Math.max(page, 0) * Math.max(size, 1), found.size());
        int to = Math.min(from + Math.max(size, 1), found.size());
        return new ScriptVersionPage(found.subList(from, to).stream().map(this::versionView).toList(),
                page, size, found.size());
    }

    @Transactional(readOnly = true)
    public ScriptVersionView getVersion(long projectId, long scriptId, long versionId) {
        requireVisible(projectId);
        requireScript(projectId, scriptId);
        return versionView(versions.findByProjectIdAndScriptIdAndId(projectId, scriptId, versionId)
                .orElseThrow(() -> new DomainException(404, "SCRIPT_VERSION_NOT_FOUND",
                        "The script version was not found.")));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppendedVersion appendVersion(long projectId, long scriptId, DefinitionBody body, long expectedVersion,
                                         String traceId) {
        requireVisible(projectId);
        actors.requireAdmin();
        ProjectScript script = requireScript(projectId, scriptId);
        requireVersion(script, expectedVersion);
        ScriptDefinitionPolicy.Validated definition = validate(body);
        long nextNumber = versions.findFirstByProjectIdAndScriptIdOrderByVersionNoDesc(projectId, scriptId)
                .map(latest -> latest.getVersionNo() + 1).orElse(1L);
        Long actorId = actors.currentUserId();
        ScriptVersion version = versions.saveAndFlush(new ScriptVersion(projectId, scriptId, nextNumber,
                definition.executable(), definition.argsTemplate(), definition.parameterSchema(),
                definition.cwdRelativePath(), definition.kind(), definition.sensitiveCategory(),
                definition.timeoutSeconds(), definition.sourceFile(), definition.manifestDigest(),
                "scripts/" + projectId + "/" + scriptId + "/" + nextNumber + ".json", actorId));
        int updated = jdbc.update("""
                UPDATE project_scripts SET current_version_id = ?, version = version + 1
                WHERE id = ? AND version = ?
                """, version.getId(), scriptId, expectedVersion);
        if (updated != 1) {
            throw new DomainException(412, "PRECONDITION_FAILED", "The script changed; reload it before appending.");
        }
        entityManager.clear();
        audit.record(actorId, projectId, "SCRIPT_VERSION_APPEND", "SCRIPT", Long.toString(scriptId), "SUCCESS",
                "Appended immutable script version " + nextNumber + ".", traceId);
        return new AppendedVersion(versionView(version), view(requireScript(projectId, scriptId)));
    }

    private void pinFirstVersion(long scriptId, long versionId) {
        int updated = jdbc.update("""
                UPDATE project_scripts SET current_version_id = ?, enabled = b'1', version = version + 1
                WHERE id = ? AND version = 0 AND current_version_id IS NULL
                """, versionId, scriptId);
        if (updated != 1) {
            throw new DomainException(409, "SCRIPT_HEAD_CONFLICT", "The script head could not be pinned.");
        }
        entityManager.clear();
    }

    private ScriptDefinitionPolicy.Validated validate(DefinitionBody body) {
        return ScriptDefinitionPolicy.validate(body.executable(), json.valueToTree(body.argsTemplate()),
                body.parameterSchema(), body.cwdRelativePath(), body.kind(), body.sensitiveCategory(),
                body.timeoutSeconds(), body.sourceFile());
    }

    private void requireVisible(long projectId) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.VIEW);
    }

    private ProjectScript requireScript(long projectId, long scriptId) {
        ProjectScript script = scripts.findById(scriptId)
                .orElseThrow(() -> new DomainException(404, "SCRIPT_NOT_FOUND", "The script was not found."));
        if (!script.getProjectId().equals(projectId)) {
            throw new DomainException(404, "SCRIPT_NOT_FOUND", "The script was not found.");
        }
        return script;
    }

    private static void requireVersion(ProjectScript script, long expectedVersion) {
        if (script.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED", "The script changed; reload it before updating.");
        }
    }

    private ProjectQueryService.ScriptView view(ProjectScript script) {
        ScriptVersion current = script.getCurrentVersionId() == null ? null
                : versions.findByProjectIdAndScriptIdAndId(script.getProjectId(), script.getId(),
                        script.getCurrentVersionId()).orElse(null);
        return new ProjectQueryService.ScriptView(script.getId().toString(), script.getProjectId().toString(),
                script.getName(), script.getDisplayName(), current == null ? "" : displayCommand(current),
                script.isEnabled(), script.isArchived(), script.getVersion(),
                script.getCurrentVersionId() == null ? null : script.getCurrentVersionId().toString());
    }

    private ScriptVersionView versionView(ScriptVersion version) {
        return new ScriptVersionView(version.getId().toString(), version.getProjectId().toString(),
                version.getScriptId().toString(), version.getVersionNo(),
                new DefinitionView(version.getExecutable(), json.readTree(version.getArgsTemplate()),
                        json.readTree(version.getParameterSchema()), version.getCwdRelativePath(),
                        version.getKind(), version.getSensitiveCategory(), version.getTimeoutSeconds(),
                        version.getSourceFile()),
                "sha256:" + version.getManifestDigest(), version.getCreatedBy().toString(),
                version.getCreatedAt());
    }

    private String displayCommand(ScriptVersion version) {
        StringBuilder command = new StringBuilder(version.getExecutable());
        JsonNode template = json.readTree(version.getArgsTemplate());
        for (JsonNode argument : template) {
            command.append(' ').append(argument.asText());
        }
        return command.toString();
    }

    public record DefinitionBody(@NotBlank @Size(max = 1024) String executable,
                                 @NotNull @Size(max = ScriptDefinitionPolicy.MAX_ARGS)
                                 List<@NotBlank @Size(max = 4096) String> argsTemplate,
                                 @NotNull JsonNode parameterSchema,
                                 @NotBlank @Size(max = 1024) String cwdRelativePath,
                                 @NotBlank String kind, @NotBlank String sensitiveCategory,
                                 @Min(1) @Max(86400) int timeoutSeconds,
                                 @Size(max = 1024) String sourceFile) {
    }

    public record CreateScriptBody(@NotBlank @Size(max = 100) String name, @NotBlank @Size(max = 200) String displayName,
                                   @NotNull @Valid DefinitionBody definition) {
    }

    public record UpdateScriptBody(@Size(max = 200) String displayName, @Size(max = 100) String name, Boolean enabled) {
    }

    public record DefinitionView(String executable, JsonNode argsTemplate, JsonNode parameterSchema,
                                 String cwdRelativePath, String kind, String sensitiveCategory, int timeoutSeconds,
                                 String sourceFile) {
    }

    public record ScriptVersionView(String id, String projectId, String scriptId, long versionNo,
                                    DefinitionView definition, String manifestDigest, String createdBy,
                                    Instant createdAt) {
    }

    public record ScriptsPage(List<ProjectQueryService.ScriptView> items, int page, int size, long total) {
    }

    public record ScriptVersionPage(List<ScriptVersionView> items, int page, int size, long total) {
    }

    public record AppendedVersion(ScriptVersionView version, ProjectQueryService.ScriptView script) {
    }
}
