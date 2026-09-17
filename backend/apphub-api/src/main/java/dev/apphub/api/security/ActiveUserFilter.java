package dev.apphub.api.security;

import dev.apphub.api.web.Problems;
import dev.apphub.core.identity.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Recheck the database before CSRF, logout, authorization or controller dispatch. */
public class ActiveUserFilter extends OncePerRequestFilter {
    public static final String AUTHENTICATED_AT = "apphub.authenticatedAt";
    private static final long MAX_SESSION_AGE_MILLIS = java.time.Duration.ofHours(8).toMillis();
    private final UserRepository users;
    private final Problems problems;

    public ActiveUserFilter(UserRepository users, Problems problems) {
        this.users = users;
        this.problems = problems;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AppPrincipal principal) {
            boolean enabled;
            try {
                enabled = users.findById(principal.getUserId())
                        .map(user -> user.isEnabled() && user.getSessionVersion() == principal.getSessionVersion())
                        .orElse(false);
            } catch (DataAccessException error) {
                problems.write(request, response, 503, "SERVICE_UNAVAILABLE", "Authentication is temporarily unavailable.");
                return;
            }
            var session = request.getSession(false);
            Object authenticatedAt = session == null ? null : session.getAttribute(AUTHENTICATED_AT);
            boolean expired = !(authenticatedAt instanceof Long issuedAt)
                    || System.currentTimeMillis() - issuedAt >= MAX_SESSION_AGE_MILLIS;
            if (!enabled || expired) {
                SecurityContextHolder.clearContext();
                if (session != null) {
                    session.invalidate();
                }
                problems.write(request, response, 401, "UNAUTHENTICATED", "Authentication is required.");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
