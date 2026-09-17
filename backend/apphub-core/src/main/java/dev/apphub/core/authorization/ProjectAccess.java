package dev.apphub.core.authorization;

import java.util.Set;

/**
 * Authorization facts read from the database for one request. Nothing here is cached in the session, so a
 * revoked membership or capability takes effect on the next request.
 */
public record ProjectAccess(boolean enabled, boolean globalAdmin, ProjectRole role, Set<Capability> capabilities) {

    public ProjectAccess {
        capabilities = capabilities == null ? Set.of() : Set.copyOf(capabilities);
    }

    public boolean allows(ProjectAction action) {
        return ProjectPolicy.allows(enabled, globalAdmin, role, capabilities, action);
    }

    public void require(ProjectAction action) {
        ProjectPolicy.require(enabled, globalAdmin, role, capabilities, action);
    }
}
