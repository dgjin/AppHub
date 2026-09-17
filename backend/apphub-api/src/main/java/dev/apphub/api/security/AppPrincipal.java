package dev.apphub.api.security;

import java.io.Serial;
import java.io.Serializable;
import java.util.Collection;
import java.util.List;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/** Only identity is persisted; passwords and authorization snapshots are not session data. */
public final class AppPrincipal implements UserDetails, Serializable {
    @Serial
    private static final long serialVersionUID = 1L;
    private final Long userId;
    private final String username;
    private final long sessionVersion;

    public AppPrincipal(Long userId, String username, long sessionVersion) {
        this.userId = userId;
        this.username = username;
        this.sessionVersion = sessionVersion;
    }

    public Long getUserId() { return userId; }
    public long getSessionVersion() { return sessionVersion; }
    @Override public String getUsername() { return username; }
    @Override public String getPassword() { return ""; }
    @Override public Collection<? extends GrantedAuthority> getAuthorities() { return List.of(); }
    @Override public boolean isAccountNonExpired() { return true; }
    @Override public boolean isAccountNonLocked() { return true; }
    @Override public boolean isCredentialsNonExpired() { return true; }
    @Override public boolean isEnabled() { return true; }
}
