package dev.apphub.core.project;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Publishing affects portal display only; it never grants execution or target access. */
@Entity
@Table(name = "portal_configs")
public class PortalConfig {
    @Id
    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @NotBlank
    @Size(max = 200)
    @Column(name = "title", nullable = false, length = 200)
    private String title;

    @Column(name = "description", nullable = false, length = 4000, columnDefinition = "varchar(4000) default ''")
    private String description = "";

    @Column(name = "category", nullable = false, length = 64, columnDefinition = "varchar(64) default ''")
    private String category = "";

    @Pattern(regexp = "DEFAULT|CODE|WEB|SERVICE|DATABASE")
    @Column(name = "icon_type", nullable = false, length = 16, columnDefinition = "varchar(16) default 'DEFAULT'")
    private String iconType = "DEFAULT";

    @Size(max = 2048)
    @Column(name = "external_url", length = 2048)
    private String externalUrl;

    @Size(max = 2048)
    @Column(name = "doc_url", length = 2048)
    private String docUrl;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "published", nullable = false)
    private boolean published;

    @Column(name = "access_level", nullable = false, length = 32,
            columnDefinition = "varchar(32) default 'PROJECT_MEMBERS'")
    private String accessLevel = "PROJECT_MEMBERS";

    @Size(max = 40)
    @Column(name = "badge", length = 40)
    private String badge;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected PortalConfig() {
    }

    public PortalConfig(Long projectId, String title) {
        this.projectId = projectId;
        this.title = title;
    }

    public Long getProjectId() {
        return projectId;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public String getCategory() {
        return category;
    }

    public String getIconType() {
        return iconType;
    }

    public String getExternalUrl() {
        return externalUrl;
    }

    public String getDocUrl() {
        return docUrl;
    }

    public boolean isPublished() {
        return published;
    }

    public String getAccessLevel() {
        return accessLevel;
    }

    public String getBadge() {
        return badge;
    }

    public Long getVersion() {
        return version;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public void setDescription(String description) {
        this.description = description == null ? "" : description;
    }

    public void setCategory(String category) {
        this.category = category == null ? "" : category;
    }

    public void setIconType(String iconType) {
        this.iconType = iconType;
    }

    public void setExternalUrl(String externalUrl) {
        this.externalUrl = externalUrl;
    }

    public void setDocUrl(String docUrl) {
        this.docUrl = docUrl;
    }

    public void setPublished(boolean published) {
        this.published = published;
    }

    public void setBadge(String badge) {
        this.badge = badge;
    }
}
