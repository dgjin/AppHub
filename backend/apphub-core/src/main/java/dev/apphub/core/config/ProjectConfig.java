package dev.apphub.core.config;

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

/** Stable identity and current head for one controlled configuration path; bodies live in config_versions. */
@Entity
@Table(name = "project_configs")
public class ProjectConfig {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @NotBlank
    @Size(max = 1024)
    @Column(name = "relative_path", nullable = false, length = 1024, updatable = false)
    private String relativePath;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "path_hash", nullable = false, length = 64, updatable = false)
    private String pathHash;

    @Column(name = "current_version_id", updatable = false, insertable = false)
    private Long currentVersionId;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected ProjectConfig() {
    }

    public ProjectConfig(Long projectId, String relativePath, String pathHash) {
        this.projectId = projectId;
        this.relativePath = relativePath;
        this.pathHash = pathHash;
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public String getRelativePath() {
        return relativePath;
    }

    public String getPathHash() {
        return pathHash;
    }

    public Long getCurrentVersionId() {
        return currentVersionId;
    }

    public Long getVersion() {
        return version;
    }
}
