package dev.apphub.core.identity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Entity
@Table(name = "app_users")
public class AppUser {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotBlank
    @Size(max = 100)
    @Column(name = "username", nullable = false, unique = true, length = 100, updatable = false)
    private String username;

    @JsonIgnore
    @NotBlank
    @Size(max = 255)
    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @NotBlank
    @Size(max = 100)
    @Column(name = "display_name", nullable = false, length = 100)
    private String displayName;

    @NotBlank
    @Pattern(regexp = "ADMIN|USER")
    @Column(name = "global_role", nullable = false, length = 16)
    private String globalRole;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    @JsonIgnore
    @Column(name = "session_version", nullable = false)
    private long sessionVersion = 0;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected AppUser() {
    }

    public AppUser(String username, String passwordHash, String displayName, String globalRole) {
        this.username = requireText(username, "username", 100);
        setPasswordHash(passwordHash);
        setDisplayName(displayName);
        setGlobalRole(globalRole);
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    @JsonIgnore
    public String getPasswordHash() {
        return passwordHash;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getGlobalRole() {
        return globalRole;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Long getVersion() {
        return version;
    }

    @JsonIgnore
    public long getSessionVersion() {
        return sessionVersion;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setEnabled(boolean enabled) {
        if (this.enabled && !enabled) {
            sessionVersion++;
        }
        this.enabled = enabled;
    }

    public void setGlobalRole(String globalRole) {
        if (!"ADMIN".equals(globalRole) && !"USER".equals(globalRole)) {
            throw new IllegalArgumentException("globalRole must be ADMIN or USER");
        }
        if ("ADMIN".equals(this.globalRole) && "USER".equals(globalRole)) {
            sessionVersion++;
        }
        this.globalRole = globalRole;
    }

    public void setDisplayName(String displayName) {
        this.displayName = requireText(displayName, "displayName", 100);
    }

    public void setPasswordHash(String passwordHash) {
        String validatedHash = requireText(passwordHash, "passwordHash", 255);
        if (this.passwordHash != null && !this.passwordHash.equals(validatedHash)) {
            sessionVersion++;
        }
        this.passwordHash = validatedHash;
    }

    private static String requireText(String value, String field, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(field + " must be nonblank and at most " + maxLength + " characters");
        }
        return value;
    }
}
