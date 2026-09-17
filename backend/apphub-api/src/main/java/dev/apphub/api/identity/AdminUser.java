package dev.apphub.api.identity;

import dev.apphub.core.identity.AppUser;
import java.time.Instant;

public record AdminUser(String id, String username, String displayName, String globalRole,
                        boolean enabled, long version, Instant createdAt) {
    public static AdminUser from(AppUser user) {
        return new AdminUser(user.getId().toString(), user.getUsername(), user.getDisplayName(),
                user.getGlobalRole(), user.isEnabled(), user.getVersion(), user.getCreatedAt());
    }
}
