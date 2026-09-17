package dev.apphub.core.authorization;

import dev.apphub.core.error.DomainException;

import java.util.Objects;
import java.util.Set;

// Authorization only; path, state and confirmation checks remain mandatory for administrators too.
public final class ProjectPolicy {
    private ProjectPolicy() {
    }

    public static boolean allows(boolean enabled, boolean globalAdmin, ProjectRole role,
                                 Set<Capability> capabilities, ProjectAction action) {
        Objects.requireNonNull(action, "Project action must not be null");
        if (!enabled) {
            return false;
        }
        if (globalAdmin) {
            return true;
        }
        if (role == null) {
            return false;
        }

        boolean maintainer = role == ProjectRole.MAINTAINER;
        boolean operator = role == ProjectRole.OPERATOR || maintainer;
        Set<Capability> granted = capabilities == null ? Set.of() : capabilities;
        return switch (action) {
            case VIEW -> true;
            case RUN, STOP -> operator;
            case EDIT -> maintainer;
            case MANAGE_MEMBERS -> false;
            case USE_SECRET -> operator && granted.contains(Capability.SECRET_USE);
            case MANAGE_SECRET -> maintainer && granted.contains(Capability.SECRET_MANAGE);
            case REVEAL_SECRET -> maintainer && granted.contains(Capability.SECRET_REVEAL);
            case DEPLOY_NONPROD -> maintainer && granted.contains(Capability.DEPLOY_NONPROD);
            case DEPLOY_PROD -> maintainer && granted.contains(Capability.DEPLOY_PROD);
            case CLEANUP -> maintainer && granted.contains(Capability.CLEANUP);
        };
    }

    public static void require(boolean enabled, boolean globalAdmin, ProjectRole role,
                               Set<Capability> capabilities, ProjectAction action) {
        if (!allows(enabled, globalAdmin, role, capabilities, action)) {
            throw new DomainException(403, "FORBIDDEN", "Project action is not permitted");
        }
    }
}
