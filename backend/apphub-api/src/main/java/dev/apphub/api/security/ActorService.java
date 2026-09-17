package dev.apphub.api.security;

import dev.apphub.core.error.DomainException;
import dev.apphub.core.identity.AppUser;
import dev.apphub.core.identity.UserRepository;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class ActorService {
    private final UserRepository users;

    public ActorService(UserRepository users) {
        this.users = users;
    }

    public Long currentUserId() {
        return currentUser().getId();
    }

    public boolean isAdmin() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof AppPrincipal principal)) {
            return false;
        }
        return users.findById(principal.getUserId())
                .filter(user -> user.isEnabled() && user.getSessionVersion() == principal.getSessionVersion())
                .map(user -> "ADMIN".equals(user.getGlobalRole()))
                .orElse(false);
    }

    public void requireAdmin() {
        if (!"ADMIN".equals(currentUser().getGlobalRole())) {
            throw new DomainException(403, "FORBIDDEN", "Administrator access is required.");
        }
    }

    public AppUser currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof AppPrincipal principal)) {
            throw unauthenticated();
        }
        return users.findById(principal.getUserId()).filter(user -> user.isEnabled() && user.getSessionVersion() == principal.getSessionVersion())
                .orElseThrow(ActorService::unauthenticated);
    }

    private static DomainException unauthenticated() {
        return new DomainException(401, "UNAUTHENTICATED", "Authentication is required.");
    }
}
