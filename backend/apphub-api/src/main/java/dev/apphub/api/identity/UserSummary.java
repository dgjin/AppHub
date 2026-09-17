package dev.apphub.api.identity;

import dev.apphub.core.identity.AppUser;

public record UserSummary(String id, String username, String displayName, String globalRole) {
    public static UserSummary from(AppUser user) {
        return new UserSummary(user.getId().toString(), user.getUsername(), user.getDisplayName(), user.getGlobalRole());
    }
}
