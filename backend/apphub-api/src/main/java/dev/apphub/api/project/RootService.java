package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.project.ProjectRoot;
import dev.apphub.core.project.ProjectRootRepository;
import dev.apphub.core.project.RootPathPolicy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class RootService {
    private static final int MAX_PAGE_SIZE = 100;
    private final ProjectRootRepository roots;
    private final RootProperties properties;
    private final ActorService actors;
    private final AuditService audit;

    public RootService(ProjectRootRepository roots, RootProperties properties, ActorService actors, AuditService audit) {
        this.roots = roots;
        this.properties = properties;
        this.actors = actors;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public RootPage list(int page, int size) {
        actors.requireAdmin();
        Page<ProjectRoot> result = roots.findAll(
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE), Sort.by("id")));
        return new RootPage(result.getContent().stream().map(Root::from).toList(),
                page, size, result.getTotalElements());
    }

    @Transactional
    public Root create(CreateRootRequest input, String traceId) {
        actors.requireAdmin();
        RootPathPolicy.RegisteredRoot resolved =
                RootPathPolicy.canonicalize(input.path(), properties.allowedBases());
        RootPathPolicy.requireNoOverlap(resolved.canonicalPath(), roots.findAllCanonicalPaths());
        if (roots.existsByPathHash(resolved.pathHash())) {
            throw new DomainException(409, "ROOT_EXISTS", "The directory is already registered.");
        }
        Long actorId = actors.currentUserId();
        ProjectRoot saved = roots.saveAndFlush(
                new ProjectRoot(input.name().trim(), resolved.canonicalPath(), resolved.pathHash(), actorId));
        audit.record(actorId, null, "ROOT_CREATE", "ROOT", saved.getId().toString(), "SUCCESS",
                "Registered a controlled root.", traceId);
        return Root.from(saved);
    }

    @Transactional(readOnly = true)
    public ProjectRoot requireEnabledRoot(long rootId) {
        actors.requireAdmin();
        ProjectRoot root = roots.findById(rootId)
                .orElseThrow(() -> new DomainException(404, "ROOT_NOT_FOUND", "The root was not found."));
        if (!root.isEnabled()) {
            throw new DomainException(409, "ROOT_DISABLED", "The root is disabled.");
        }
        return root;
    }

    public record CreateRootRequest(String name, String path) {
    }

    public record Root(String id, String name, String canonicalPath, boolean enabled, String createdBy, long version) {
        static Root from(ProjectRoot root) {
            return new Root(root.getId().toString(), root.getName(), root.getCanonicalPath(), root.isEnabled(),
                    root.getCreatedBy().toString(), root.getVersion());
        }
    }

    public record RootPage(List<Root> items, int page, int size, long total) {
    }
}
