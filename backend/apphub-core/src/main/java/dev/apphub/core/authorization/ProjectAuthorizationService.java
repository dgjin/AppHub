package dev.apphub.core.authorization;

import dev.apphub.core.error.DomainException;
import dev.apphub.core.identity.AppUser;
import dev.apphub.core.identity.UserRepository;
import dev.apphub.core.project.ProjectMemberCapabilityRepository;
import dev.apphub.core.project.ProjectMemberRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * Resolves current project authorization on every call. A caller without membership must not be able to tell
 * an existing project from a missing one, so both produce the same 404.
 */
@Service
public class ProjectAuthorizationService {
    private final UserRepository users;
    private final ProjectMemberRepository members;
    private final ProjectMemberCapabilityRepository capabilities;

    public ProjectAuthorizationService(UserRepository users, ProjectMemberRepository members,
                                       ProjectMemberCapabilityRepository capabilities) {
        this.users = users;
        this.members = members;
        this.capabilities = capabilities;
    }

    @Transactional(readOnly = true)
    public ProjectAccess accessTo(long userId, long projectId) {
        AppUser user = users.findById(userId).orElseThrow(ProjectAuthorizationService::notFound);
        boolean admin = "ADMIN".equals(user.getGlobalRole());
        var member = members.findByProjectIdAndUserId(projectId, userId);
        if (member.isEmpty()) {
            if (!admin) {
                throw notFound();
            }
            // A global administrator is authorized by current global role, not by a fabricated membership.
            return new ProjectAccess(user.isEnabled(), true, null, Set.of());
        }
        Set<Capability> granted = capabilities.findByMemberId(member.get().getId()).stream()
                .map(capability -> Capability.valueOf(capability.getCapability()))
                .collect(Collectors.toUnmodifiableSet());
        return new ProjectAccess(user.isEnabled(), admin,
                ProjectRole.valueOf(member.get().getProjectRole()), granted);
    }

    /** Authorization only; path, version, state and confirmation checks stay mandatory for administrators too. */
    @Transactional(readOnly = true)
    public ProjectAccess require(long userId, long projectId, ProjectAction action) {
        ProjectAccess access = accessTo(userId, projectId);
        access.require(action);
        return access;
    }

    private static DomainException notFound() {
        return new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found.");
    }
}
