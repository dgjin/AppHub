package dev.apphub.api.security;

import dev.apphub.api.web.Problems;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

public class LoginRateLimitFilter extends OncePerRequestFilter {
    private final LoginRateLimiter limiter;
    private final Problems problems;

    public LoginRateLimitFilter(LoginRateLimiter limiter, Problems problems) {
        this.limiter = limiter;
        this.problems = problems;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod())
                || !"/api/v1/auth/login".equals(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long retry = limiter.retryAfter(request.getRemoteAddr());
        if (retry > 0) {
            response.setHeader("Retry-After", Long.toString(retry));
            problems.write(request, response, 429, "LOGIN_RATE_LIMITED", "Too many login attempts. Try again later.");
            return;
        }
        String contentType = request.getContentType();
        if (contentType == null || !contentType.split(";", 2)[0].trim()
                .equalsIgnoreCase(MediaType.APPLICATION_FORM_URLENCODED_VALUE)) {
            problems.write(request, response, 415, "UNSUPPORTED_MEDIA_TYPE", "Login requires form-encoded credentials.");
            return;
        }
        chain.doFilter(request, response);
    }
}
