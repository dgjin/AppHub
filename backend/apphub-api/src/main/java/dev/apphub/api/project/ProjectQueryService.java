package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.execution.ServiceInstanceRepository;
import dev.apphub.core.project.PortalConfig;
import dev.apphub.core.project.PortalConfigRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.ProjectTag;
import dev.apphub.core.project.ProjectTagRepository;
import dev.apphub.core.project.Tag;
import dev.apphub.core.project.TagRepository;
import dev.apphub.core.project.UserFavoriteRepository;
import dev.apphub.core.script.ProjectScript;
import dev.apphub.core.script.ProjectScriptRepository;
import dev.apphub.core.script.ScriptVersion;
import dev.apphub.core.script.ScriptVersionRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Read access and archival for projects, always filtered by current authorization. */
@Service
public class ProjectQueryService {
    private static final Set<String> SORT_FIELDS = Set.of("id", "name", "lastScannedAt");
    private static final int MAX_PAGE_SIZE = 100;

    private final ProjectRepository projects;
    private final ProjectScriptRepository scripts;
    private final ScriptVersionRepository scriptVersions;
    private final ProjectTagRepository projectTags;
    private final TagRepository tags;
    private final PortalConfigRepository portals;
    private final UserFavoriteRepository favorites;
    private final ExecutionJobRepository jobs;
    private final ServiceInstanceRepository instances;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final ObjectMapper json;

    public ProjectQueryService(ProjectRepository projects, ProjectScriptRepository scripts,
                               ScriptVersionRepository scriptVersions, ProjectTagRepository projectTags,
                               TagRepository tags, PortalConfigRepository portals, UserFavoriteRepository favorites,
                               ExecutionJobRepository jobs, ServiceInstanceRepository instances,
                               ProjectAuthorizationService authorization, ActorService actors, AuditService audit,
                               ObjectMapper json) {
        this.projects = projects;
        this.scripts = scripts;
        this.scriptVersions = scriptVersions;
        this.projectTags = projectTags;
        this.tags = tags;
        this.portals = portals;
        this.favorites = favorites;
        this.jobs = jobs;
        this.instances = instances;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public ProjectsPage list(int page, int size, String query, String ecosystem, String scanStatus,
                             Boolean favoriteOnly, Long rootId, String sort, String direction) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE || !SORT_FIELDS.contains(sort)
                || !("asc".equals(direction) || "desc".equals(direction))) {
            throw new DomainException(400, "INVALID_REQUEST", "Invalid pagination or sorting parameters.");
        }
        Long actorId = actors.currentUserId();
        boolean admin = actors.isAdmin();
        Sort order = Sort.by(Sort.Direction.fromString(direction), sort);
        if (!"id".equals(sort)) {
            order = order.and(Sort.by("id"));
        }
        // Archived projects stay out of the default authorized listing; archival preserves history instead
        // of deleting it.
        Page<Project> found = projects.findAuthorized(actorId, admin, false, rootId,
                blankToNull(ecosystem), blankToNull(scanStatus), blankToNull(query),
                Boolean.TRUE.equals(favoriteOnly), PageRequest.of(page, size, order));
        List<Long> ids = found.getContent().stream().map(Project::getId).toList();
        Map<Long, List<String>> tagsByProject = tagsFor(ids);
        Map<Long, List<ScriptView>> scriptsByProject = scriptsFor(ids);
        Set<Long> favoriteIds = favoriteIds(actorId, ids);
        Map<Long, PortalConfig> portalsByProject = portals.findAllById(ids).stream()
                .collect(Collectors.toMap(PortalConfig::getProjectId, portal -> portal));
        List<ProjectView> items = found.getContent().stream()
                .map(project -> view(project, tagsByProject, scriptsByProject, favoriteIds,
                        portalsByProject.get(project.getId())))
                .toList();
        return new ProjectsPage(items, page, size, found.getTotalElements());
    }

    @Transactional(readOnly = true)
    public ProjectView get(long projectId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.VIEW);
        Project project = projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
        List<Long> ids = List.of(projectId);
        PortalConfig portal = portals.findById(projectId).orElse(null);
        return view(project, tagsFor(ids), scriptsFor(ids), favoriteIds(actorId, ids), portal);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void archive(long projectId, long expectedVersion, String traceId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.VIEW);
        actors.requireAdmin();
        Project project = projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
        if (project.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED", "The project changed; reload it before archiving.");
        }
        if (jobs.countActiveForProject(projectId) > 0 || instances.countNotStopped(projectId) > 0) {
            throw new DomainException(409, "PROJECT_BUSY",
                    "Active jobs or service instances must finish before the project can be archived.");
        }
        if (project.isArchived()) {
            return;
        }
        project.setArchived(true);
        projects.flush();
        audit.record(actorId, projectId, "PROJECT_ARCHIVE", "PROJECT", Long.toString(projectId), "SUCCESS",
                "Archived the project without deleting history.", traceId);
    }

    private ProjectView view(Project project, Map<Long, List<String>> tagsByProject,
                             Map<Long, List<ScriptView>> scriptsByProject, Set<Long> favoriteIds,
                             PortalConfig portal) {
        return new ProjectView(project.getId().toString(), project.getRootId().toString(), project.getName(),
                project.getRelativePath(), project.getEcosystem(), project.getFramework(), project.getDescription(),
                project.getVersion(), project.getDetectedVersion(), project.getGitBranch(),
                tagsByProject.getOrDefault(project.getId(), List.of()),
                scriptsByProject.getOrDefault(project.getId(), List.of()),
                favoriteIds.contains(project.getId()), project.isArchived(), project.getScanStatus(),
                project.getLastScannedAt(), portal == null ? null : PortalView.from(portal),
                List.of(), null);
    }

    private Map<Long, List<String>> tagsFor(List<Long> projectIds) {
        if (projectIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<Long>> tagIdsByProject = new LinkedHashMap<>();
        Set<Long> referenced = new HashSet<>();
        for (Long projectId : projectIds) {
            List<Long> tagIds = projectTags.findByProjectId(projectId).stream().map(ProjectTag::getTagId).toList();
            tagIdsByProject.put(projectId, tagIds);
            referenced.addAll(tagIds);
        }
        Map<Long, String> names = tags.findAllById(referenced).stream()
                .collect(Collectors.toMap(Tag::getId, Tag::getName));
        return tagIdsByProject.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                entry -> entry.getValue().stream().map(names::get).filter(Objects::nonNull).sorted().toList()));
    }

    private Map<Long, List<ScriptView>> scriptsFor(List<Long> projectIds) {
        return projectIds.stream().collect(Collectors.toMap(id -> id,
                id -> scripts.findByProjectIdOrderByName(id).stream().map(this::scriptView).toList()));
    }

    private ScriptView scriptView(ProjectScript script) {
        ScriptVersion current = script.getCurrentVersionId() == null ? null
                : scriptVersions.findByProjectIdAndScriptIdAndId(script.getProjectId(), script.getId(),
                        script.getCurrentVersionId()).orElse(null);
        return new ScriptView(script.getId().toString(), script.getProjectId().toString(), script.getName(),
                script.getDisplayName(), current == null ? "" : displayCommand(current), script.isEnabled(),
                script.isArchived(), script.getVersion(),
                script.getCurrentVersionId() == null ? null : script.getCurrentVersionId().toString());
    }

    /** Display-only rendering of an approved script; an unreadable template degrades to the executable. */
    private String displayCommand(ScriptVersion version) {
        try {
            JsonNode template = json.readTree(version.getArgsTemplate());
            if (!template.isArray()) {
                return version.getExecutable();
            }
            StringBuilder command = new StringBuilder(version.getExecutable());
            for (JsonNode argument : template) {
                command.append(' ').append(argument.asText());
            }
            return command.toString();
        } catch (RuntimeException unreadable) {
            return version.getExecutable();
        }
    }

    private Set<Long> favoriteIds(Long actorId, List<Long> projectIds) {
        return favorites.findByUserId(actorId).stream().map(favorite -> favorite.getProjectId())
                .filter(projectIds::contains).collect(Collectors.toUnmodifiableSet());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public record ProjectsPage(List<ProjectView> items, int page, int size, long total) {
    }

    public record ScriptView(String id, String projectId, String name, String displayName, String displayCommand,
                             boolean enabled, boolean archived, long version, String currentVersionId) {
    }

    public record PortalView(String title, String description, String category, String iconType, String externalUrl,
                             String docUrl, boolean published, String accessLevel, String badge, long version) {
        static PortalView from(PortalConfig portal) {
            return new PortalView(portal.getTitle(), portal.getDescription(), portal.getCategory(),
                    portal.getIconType(), portal.getExternalUrl(), portal.getDocUrl(), portal.isPublished(),
                    portal.getAccessLevel(), portal.getBadge(), portal.getVersion());
        }
    }

    public record ProjectView(String id, String rootId, String name, String relativePath, String ecosystem,
                              String framework, String description, long version, String detectedVersion,
                              String gitBranch, List<String> tags, List<ScriptView> scripts, boolean isFavorite,
                              boolean archived, String scanStatus, java.time.Instant lastScannedAt,
                              PortalView portalConfig, List<Object> deploymentTargets, Object process) {
    }
}
