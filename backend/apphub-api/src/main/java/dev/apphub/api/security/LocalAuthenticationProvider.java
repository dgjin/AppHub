package dev.apphub.api.security;

import dev.apphub.core.identity.AppUser;
import dev.apphub.core.identity.UserRepository;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class LocalAuthenticationProvider implements AuthenticationProvider {
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final String dummyHash;

    public LocalAuthenticationProvider(UserRepository users, PasswordEncoder passwords) {
        this.users = users;
        this.passwords = passwords;
        this.dummyHash = passwords.encode(java.util.UUID.randomUUID().toString());
    }

    @Override
    public Authentication authenticate(Authentication authentication) {
        String username = authentication.getName();
        String password = authentication.getCredentials() instanceof String value ? value : "";
        if (!PasswordPolicy.isValid(password) || username == null || username.length() > 64) {
            throw invalidCredentials();
        }
        try {
            AppUser user = users.findByUsernameIgnoreCase(username).orElse(null);
            boolean matches = passwords.matches(password, user == null ? dummyHash : user.getPasswordHash());
            if (!matches || user == null || !user.isEnabled()) {
                throw invalidCredentials();
            }
            AppPrincipal principal = new AppPrincipal(user.getId(), user.getUsername(), user.getSessionVersion());
            return UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        } catch (AuthenticationException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            // Omit the cause because Spring logs this exception and it may contain sensitive details.
            throw new InternalAuthenticationServiceException("Authentication is temporarily unavailable.");
        }
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(authentication);
    }

    private static BadCredentialsException invalidCredentials() {
        return new BadCredentialsException("Invalid username or password.");
    }
}
