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
import java.time.temporal.ChronoUnit;

/**
 * Manually registered shared portal entry. Display metadata only: the url is a browser navigation
 * target that is never fetched server-side, and uploaded icon bytes are served solely by the icon
 * endpoint, never inlined into a JSON body.
 */
@Entity
@Table(name = "portal_custom_apps")
public class PortalCustomApp {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotBlank
    @Size(max = 200)
    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @NotBlank
    @Size(max = 4000)
    @Column(name = "description", nullable = false, length = 4000)
    private String description;

    @NotBlank
    @Size(max = 2048)
    @Pattern(regexp = "https?://.*")
    @Column(name = "url", nullable = false, length = 2048)
    private String url;

    @Size(max = 64)
    @Column(name = "category", nullable = false, length = 64, columnDefinition = "varchar(64) default ''")
    private String category = "";

    @Pattern(regexp = "AUTO|URL|UPLOAD")
    @Column(name = "icon_type", nullable = false, length = 16, columnDefinition = "varchar(16) default 'AUTO'")
    private String iconType = "AUTO";

    @Size(max = 2048)
    @Column(name = "icon_url", length = 2048)
    private String iconUrl;

    @Pattern(regexp = "image/png|image/jpeg|image/webp|image/gif|image/x-icon")
    @Column(name = "icon_content_type", length = 100)
    private String iconContentType;

    /** At most 512 KiB; the same ceiling the database CHECK enforces. */
    @Size(max = 524288)
    @Column(name = "icon_bytes", columnDefinition = "mediumblob")
    private byte[] iconBytes;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "updated_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant updatedAt;

    protected PortalCustomApp() {
    }

    public PortalCustomApp(String name, String description, String url, Long createdBy) {
        this.name = name;
        this.description = description;
        this.url = url;
        this.createdBy = createdBy;
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        this.createdAt = now;
        this.updatedAt = now;
    }

    /** AUTO performs no server-side fetch; the browser may attempt the target origin favicon. */
    public void useAutomaticIcon() {
        this.iconType = "AUTO";
        this.iconUrl = null;
        this.iconContentType = null;
        this.iconBytes = null;
        touch();
    }

    /** URL links an externally hosted icon and clears any previously uploaded bytes. */
    public void useLinkedIcon(String iconUrl) {
        this.iconType = "URL";
        this.iconUrl = iconUrl;
        this.iconContentType = null;
        this.iconBytes = null;
        touch();
    }

    /** UPLOAD is produced solely by the icon endpoint, never declared in a JSON body. */
    public void useUploadedIcon(String contentType, byte[] bytes) {
        this.iconType = "UPLOAD";
        this.iconUrl = null;
        this.iconContentType = contentType;
        this.iconBytes = bytes;
        touch();
    }

    private void touch() {
        this.updatedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public String getUrl() {
        return url;
    }

    public String getCategory() {
        return category;
    }

    public String getIconType() {
        return iconType;
    }

    public String getIconUrl() {
        return iconUrl;
    }

    public String getIconContentType() {
        return iconContentType;
    }

    public byte[] getIconBytes() {
        return iconBytes;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public Long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setName(String name) {
        this.name = name;
        touch();
    }

    public void setDescription(String description) {
        this.description = description;
        touch();
    }

    public void setUrl(String url) {
        this.url = url;
        touch();
    }

    public void setCategory(String category) {
        this.category = category == null ? "" : category;
        touch();
    }
}
