package dev.apphub.core.project;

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

/** A registered controlled directory; canonical_path is never trusted as an authorization token. */
@Entity
@Table(name = "project_roots")
public class ProjectRoot {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotBlank
    @Size(max = 100)
    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @NotBlank
    @Size(max = 4096)
    @Column(name = "canonical_path", nullable = false, length = 4096)
    private String canonicalPath;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "path_hash", nullable = false, length = 64, updatable = false)
    private String pathHash;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected ProjectRoot() {
    }

    public ProjectRoot(String name, String canonicalPath, String pathHash, Long createdBy) {
        this.name = name;
        this.canonicalPath = canonicalPath;
        this.pathHash = pathHash;
        this.createdBy = createdBy;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getCanonicalPath() {
        return canonicalPath;
    }

    public String getPathHash() {
        return pathHash;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public Long getVersion() {
        return version;
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
}
