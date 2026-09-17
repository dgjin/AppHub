package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.project.PortalConfig;
import dev.apphub.core.project.PortalConfigRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.ProjectTag;
import dev.apphub.core.project.ProjectTagRepository;
import dev.apphub.core.project.Tag;
import dev.apphub.core.project.TagRepository;
import dev.apphub.core.project.UserFavorite;
import dev.apphub.core.project.UserFavoriteRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Per-user state and portal presentation for one project; never an execution or target authorization. */
@Service
public class ProjectMetadataService {
    private static final int MAX_TAGS = 20;
    private static final int MAX_TAG_LENGTH = 40;

    private final ProjectRepository projects;
    private final UserFavoriteRepository favorites;
    private final ProjectTagRepository projectTags;
    private final TagRepository tags;
    private final PortalConfigRepository portals;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;

    public ProjectMetadataService(ProjectRepository projects, UserFavoriteRepository favorites,
                                  ProjectTagRepository projectTags, TagRepository tags,
                                  PortalConfigRepository portals, ProjectAuthorizationService authorization,
                                  ActorService actors, AuditService audit) {
        this.projects = projects;
        this.favorites = favorites;
        this.projectTags = projectTags;
        this.tags = tags;
        this.portals = portals;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
    }

    /** Idempotent boolean assignment for the calling user only; no client-supplied owner is accepted. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean setFavorite(long projectId, boolean favorite) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.VIEW);
        requireProject(projectId);
        boolean present = favorites.existsByUserIdAndProjectId(actorId, projectId);
        if (favorite && !present) {
            favorites.save(new UserFavorite(actorId, projectId));
        } else if (!favorite && present) {
            favorites.deleteByUserIdAndProjectId(actorId, projectId);
        }
        return favorite;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<String> setTags(long projectId, List<String> requested, long expectedVersion, String traceId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.EDIT);
        Project project = requireProject(projectId);
        if (project.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED", "The project changed; reload it before saving tags.");
        }
        List<String> normalized = normalizeTags(requested);
        projectTags.deleteByProjectId(projectId);
        projectTags.flush();
        for (String name : normalized) {
            Tag tag = tags.findByName(name).orElseGet(() -> tags.save(new Tag(name)));
            projectTags.save(new ProjectTag(projectId, tag.getId()));
        }
        projectTags.flush();
        audit.record(actorId, projectId, "PROJECT_TAGS", "PROJECT", Long.toString(projectId), "SUCCESS",
                "Replaced project tags.", traceId);
        return normalized;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PortalConfig savePortal(long projectId, PortalInput input, long expectedVersion, String traceId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.EDIT);
        requireProject(projectId);
        PortalConfig portal = portals.findById(projectId).orElse(null);
        if (portal == null) {
            if (expectedVersion != 0) {
                throw new DomainException(412, "PRECONDITION_FAILED",
                        "The portal configuration does not exist yet.");
            }
            if (input.version() != 0) {
                throw new DomainException(409, "CONFLICT", "The portal configuration does not exist yet.");
            }
            portal = new PortalConfig(projectId, input.title());
        } else {
            // The header precondition is evaluated before the body version so a stale request is 412.
            if (portal.getVersion() != expectedVersion) {
                throw new DomainException(412, "PRECONDITION_FAILED",
                        "The portal configuration version does not match the If-Match header.");
            }
            if (portal.getVersion() != input.version()) {
                throw new DomainException(409, "CONFLICT",
                        "The portal configuration changed; reload it before saving.");
            }
        }
        portal.setTitle(input.title());
        portal.setDescription(input.description());
        portal.setCategory(input.category());
        portal.setIconType(input.iconType());
        portal.setExternalUrl(PortalLinks.optional(input.externalUrl(), "externalUrl"));
        portal.setDocUrl(PortalLinks.optional(input.docUrl(), "docUrl"));
        portal.setPublished(input.published());
        portal.setBadge(input.badge());
        PortalConfig saved = portals.saveAndFlush(portal);
        audit.record(actorId, projectId, "PORTAL_UPDATE", "PROJECT", Long.toString(projectId), "SUCCESS",
                "Saved portal presentation settings.", traceId);
        return saved;
    }

    @Transactional(readOnly = true)
    public PortalConfig requirePortal(long projectId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.VIEW);
        return portals.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PORTAL_NOT_FOUND", "The portal entry was not found."));
    }

    @Transactional(readOnly = true)
    public PortalApps listPortalApps(int page, int size, String category) {
        Long actorId = actors.currentUserId();
        boolean admin = actors.isAdmin();
        var authorized = projects.findAuthorized(actorId, admin, false, null, null, null, null, false,
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100), Sort.by("name").and(Sort.by("id"))));
        Set<Long> favoriteIds = favorites.findByUserId(actorId).stream()
                .map(UserFavorite::getProjectId).collect(java.util.stream.Collectors.toSet());
        List<PortalApps.App> apps = authorized.getContent().stream()
                .map(project -> portals.findById(project.getId()).map(portal -> new PortalApps.App(
                        project.getId().toString(), project.getName(), ProjectQueryService.PortalView.from(portal),
                        favoriteIds.contains(project.getId()))).orElse(null))
                .filter(java.util.Objects::nonNull)
                .filter(app -> app.portal().published())
                .filter(app -> category == null || category.isBlank() || category.equals(app.portal().category()))
                .toList();
        return new PortalApps(apps, page, size, apps.size());
    }

    private Project requireProject(long projectId) {
        return projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
    }

    private static List<String> normalizeTags(List<String> requested) {
        if (requested == null) {
            return List.of();
        }
        Set<String> distinct = new LinkedHashSet<>();
        for (String raw : requested) {
            if (raw == null || raw.isBlank() || raw.length() > MAX_TAG_LENGTH) {
                throw new DomainException(400, "INVALID_REQUEST",
                        "Tags must be nonblank and at most " + MAX_TAG_LENGTH + " characters.");
            }
            distinct.add(raw.trim());
        }
        if (distinct.size() > MAX_TAGS) {
            throw new DomainException(400, "INVALID_REQUEST", "At most " + MAX_TAGS + " tags are allowed.");
        }
        return List.copyOf(distinct);
    }

    public record PortalInput(String title, String description, String category, String iconType, String externalUrl,
                              String docUrl, boolean published, String badge, long version) {
    }

    public record PortalApps(List<App> items, int page, int size, long total) {
        public record App(String projectId, String name, ProjectQueryService.PortalView portal, boolean isFavorite) {
        }
    }
}
