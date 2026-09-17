package dev.apphub.core.config;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Append-only non-secret configuration snapshot; secret values are referenced, never embedded. */
@Entity
@Table(name = "config_versions")
public class ConfigVersion {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "config_id", nullable = false, updatable = false)
    private Long configId;

    @Positive
    @Column(name = "version_no", nullable = false, updatable = false)
    private long versionNo;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "content_digest", nullable = false, length = 64, updatable = false)
    private String contentDigest;

    @NotBlank
    @Size(max = 255)
    @Column(name = "storage_key", nullable = false, length = 255, updatable = false)
    private String storageKey;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected ConfigVersion() {
    }

    public ConfigVersion(Long projectId, Long configId, long versionNo, String contentDigest, String storageKey,
                         Long createdBy) {
        this.projectId = projectId;
        this.configId = configId;
        this.versionNo = versionNo;
        this.contentDigest = contentDigest;
        this.storageKey = storageKey;
        this.createdBy = createdBy;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getConfigId() {
        return configId;
    }

    public long getVersionNo() {
        return versionNo;
    }

    public String getContentDigest() {
        return contentDigest;
    }

    public String getStorageKey() {
        return storageKey;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
