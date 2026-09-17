package dev.apphub.core.script;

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

/**
 * Script identity and metadata only; the executable definition lives in an immutable version row.
 * current_version_id is a circular pointer, so callers insert the identity, then the version, then CAS this head.
 */
@Entity
@Table(name = "project_scripts")
public class ProjectScript {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @NotBlank
    @Size(max = 100)
    @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._-]*")
    @Column(name = "name", nullable = false, length = 100, updatable = false)
    private String name;

    @NotBlank
    @Size(max = 200)
    @Column(name = "display_name", nullable = false, length = 200)
    private String displayName;

    @Column(name = "current_version_id", updatable = false, insertable = false)
    private Long currentVersionId;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "archived", nullable = false)
    private boolean archived;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected ProjectScript() {
    }

    public ProjectScript(Long projectId, String name, String displayName) {
        this.projectId = projectId;
        this.name = name;
        this.displayName = displayName;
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

    public String getDisplayName() {
        return displayName;
    }

    public Long getCurrentVersionId() {
        return currentVersionId;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isArchived() {
        return archived;
    }

    public Long getVersion() {
        return version;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public void setArchived(boolean archived) {
        this.archived = archived;
    }
}
