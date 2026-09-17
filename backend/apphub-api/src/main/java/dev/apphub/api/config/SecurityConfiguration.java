package dev.apphub.api.config;

import dev.apphub.api.identity.UserSummary;
import dev.apphub.api.security.ActiveUserFilter;
import dev.apphub.api.security.ActorService;
import dev.apphub.api.security.AppPrincipal;
import dev.apphub.api.security.LocalAuthenticationProvider;
import dev.apphub.api.security.LoginRateLimitFilter;
import dev.apphub.api.security.LoginRateLimiter;
import dev.apphub.api.web.Problems;
import dev.apphub.api.web.TraceIdFilter;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.identity.UserRepository;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
public class SecurityConfiguration {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    LoginRateLimiter loginRateLimiter(
            @Value("${apphub.security.login-rate-limit.max-attempts:10}") int attempts,
            @Value("${apphub.security.login-rate-limit.window-seconds:60}") long windowSeconds,
            @Value("${apphub.security.login-rate-limit.max-entries:4096}") int maxEntries) {
        return new LoginRateLimiter(attempts, Duration.ofSeconds(windowSeconds), maxEntries, Clock.systemUTC());
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, LocalAuthenticationProvider provider,
            ActorService actors, UserRepository users, AuditService audit, Problems problems,
            ObjectMapper json, LoginRateLimiter limiter,
            @Value("${apphub.security.metrics-allow:127.0.0.1,::1}") List<String> metricsAllow) throws Exception {
        var csrfTokens = new HttpSessionCsrfTokenRepository();
        MetricsScrapePeers scrapePeers = new MetricsScrapePeers(metricsAllow);
        http.authenticationProvider(provider)
                .httpBasic(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .csrf(csrf -> csrf.csrfTokenRepository(csrfTokens))
                .sessionManagement(session -> session.sessionFixation(fixation -> fixation.newSession()))
                .authorizeHttpRequests(authorize -> authorize
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/csrf", "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        // Metrics scraping is peer-restricted rather than role-restricted: a collector holds
                        // no session. Loopback is the default peer; an address a containerised collector
                        // connects from must be named in apphub.security.metrics-allow. Every other peer
                        // keeps the admin requirement below, and nginx never exposes /actuator/.
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus")
                            .access((authentication, context) -> new AuthorizationDecision(
                                    scrapePeers.permits(context.getRequest().getRemoteAddr()) || actors.isAdmin()))
                        .requestMatchers("/api/v1/admin/**", "/api/v1/audit-events", "/actuator/**",
                                "/v3/api-docs", "/v3/api-docs/**", "/v3/api-docs.yaml", "/swagger-ui.html", "/swagger-ui/**")
                            .access((authentication, context) -> new AuthorizationDecision(actors.isAdmin()))
                        .requestMatchers("/api/v1/**").authenticated()
                        .anyRequest().denyAll())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, error) -> problems.write(request, response,
                                401, "UNAUTHENTICATED", "Authentication is required."))
                        .accessDeniedHandler((request, response, error) -> problems.write(request, response,
                                403, error instanceof CsrfException ? "INVALID_CSRF" : "FORBIDDEN",
                                error instanceof CsrfException ? "A valid CSRF token is required." : "Access is denied.")))
                .formLogin(form -> form
                        .loginPage("/api/v1/auth/login")
                        .loginProcessingUrl("/api/v1/auth/login")
                        .successHandler((request, response, authentication) -> {
                            AppPrincipal principal = (AppPrincipal) authentication.getPrincipal();
                            try {
                                request.getSession().setAttribute(ActiveUserFilter.AUTHENTICATED_AT, System.currentTimeMillis());
                                audit.record(principal.getUserId(), null, "AUTH_LOGIN", "USER",
                                        principal.getUserId().toString(), "SUCCESS", "Local authentication succeeded.",
                                        TraceIdFilter.traceId(request));
                                response.setContentType("application/json");
                                json.writeValue(response.getOutputStream(), UserSummary.from(actors.currentUser()));
                            } catch (RuntimeException error) {
                                SecurityContextHolder.clearContext();
                                var session = request.getSession(false);
                                if (session != null) {
                                    session.invalidate();
                                }
                                problems.write(request, response, 503, "SERVICE_UNAVAILABLE", "Authentication is temporarily unavailable.");
                            }
                        })
                        .failureHandler((request, response, error) -> {
                            SecurityContextHolder.clearContext();
                            var session = request.getSession(false);
                            if (session != null) {
                                session.invalidate();
                            }
                            boolean serviceUnavailable = error instanceof AuthenticationServiceException;
                            try {
                                audit.record(null, null, "AUTH_LOGIN", "USER", null, "FAILURE",
                                        serviceUnavailable ? "Local authentication unavailable." : "Local authentication rejected.",
                                        TraceIdFilter.traceId(request));
                            } catch (RuntimeException unavailable) {
                                problems.write(request, response, 503, "SERVICE_UNAVAILABLE", "Authentication is temporarily unavailable.");
                                return;
                            }
                            if (serviceUnavailable) {
                                problems.write(request, response, 503, "SERVICE_UNAVAILABLE", "Authentication is temporarily unavailable.");
                            } else {
                                problems.write(request, response, 401, "INVALID_CREDENTIALS", "Invalid username or password.");
                            }
                        }))
                .logout(logout -> logout
                        .logoutRequestMatcher(PathPatternRequestMatcher.withDefaults()
                                .matcher(HttpMethod.POST, "/api/v1/auth/logout"))
                        .invalidateHttpSession(true)
                        .clearAuthentication(true)
                        .logoutSuccessHandler((request, response, authentication) -> {
                            if (authentication != null && authentication.getPrincipal() instanceof AppPrincipal principal) {
                                try {
                                    audit.record(principal.getUserId(), null, "AUTH_LOGOUT", "USER",
                                            principal.getUserId().toString(), "SUCCESS", "Session ended.", TraceIdFilter.traceId(request));
                                } catch (RuntimeException unavailable) {
                                    problems.write(request, response, 503, "SERVICE_UNAVAILABLE", "Session ended but audit recording is temporarily unavailable.");
                                    return;
                                }
                            }
                            response.setStatus(204);
                        }))
                .headers(headers -> headers
                        .frameOptions(frame -> frame.deny())
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'self'"))
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER))
                        .permissionsPolicyHeader(permissions -> permissions.policy("camera=(), microphone=(), geolocation=()")))
                .addFilterBefore(new LoginRateLimitFilter(limiter, problems), CsrfFilter.class)
                .addFilterBefore(new ActiveUserFilter(users, problems), CsrfFilter.class);
        return http.build();
    }
}
