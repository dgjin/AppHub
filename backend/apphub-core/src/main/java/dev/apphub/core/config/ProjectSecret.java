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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Secret identity and head; deletion is a logical flag so existing references stay resolvable. */
@Entity
@Table(name = "project_secrets")
public class ProjectSecret {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @NotBlank
    @Size(max = 128)
    @Pattern(regexp = "[A-Za-z_][A-Za-z0-9_.-]*")
    @Column(name = "name", nullable = false, length = 128, updatable = false)
    private String name;

    @Column(name = "current_version_id", updatable = false, insertable = false)
    private Long currentVersionId;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "deleted", nullable = false)
    private boolean deleted;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected ProjectSecret() {
    }

    public ProjectSecret(Long projectId, String name) {
        this.projectId = projectId;
        this.name = name;
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public String getName() {
        return name;
    }

    public Long getCurrentVersionId() {
        return currentVersionId;
    }

    public boolean isDeleted() {
        return deleted;
    }

    public Long getVersion() {
        return version;
    }

    public void setDeleted(boolean deleted) {
        this.deleted = deleted;
    }
}
