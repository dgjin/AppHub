package dev.apphub.core.release;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * An immutable artifact registration pinned to exact build/start script versions and one configuration
 * version. Once verified the database freezes the row, so rollback always replays a known good artifact.
 */
@Entity
@Table(name = "releases")
public class Release {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "target_id", nullable = false, updatable = false)
    private Long targetId;

    @NotBlank
    @Size(max = 128)
    @Column(name = "version_label", nullable = false, length = 128, updatable = false)
    private String versionLabel;

    @NotBlank
    @Size(max = 200)
    @Column(name = "source_revision", nullable = false, length = 200, updatable = false)
    private String sourceRevision;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "artifact_digest", nullable = false, length = 64)
    private String artifactDigest;

    @NotBlank
    @Size(max = 255)
    @Column(name = "storage_key", nullable = false, length = 255)
    private String storageKey;

    @Column(name = "build_script_version_id", nullable = false, updatable = false)
    private Long buildScriptVersionId;

    @Column(name = "start_script_version_id", nullable = false, updatable = false)
    private Long startScriptVersionId;

    @Column(name = "config_version_id", nullable = false, updatable = false)
    private Long configVersionId;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "verified", nullable = false)
    private boolean verified;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected Release() {
    }

    public Release(Long projectId, Long targetId, String versionLabel, String sourceRevision, String artifactDigest,
                   String storageKey, Long buildScriptVersionId, Long startScriptVersionId, Long configVersionId) {
        this.projectId = projectId;
        this.targetId = targetId;
        this.versionLabel = versionLabel;
        this.sourceRevision = sourceRevision;
        this.artifactDigest = artifactDigest;
        this.storageKey = storageKey;
        this.buildScriptVersionId = buildScriptVersionId;
        this.startScriptVersionId = startScriptVersionId;
        this.configVersionId = configVersionId;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getTargetId() {
        return targetId;
    }

    public String getVersionLabel() {
        return versionLabel;
    }

    public String getSourceRevision() {
        return sourceRevision;
    }

    public String getArtifactDigest() {
        return artifactDigest;
    }

    public String getStorageKey() {
        return storageKey;
    }

    public Long getBuildScriptVersionId() {
        return buildScriptVersionId;
    }

    public Long getStartScriptVersionId() {
        return startScriptVersionId;
    }

    public Long getConfigVersionId() {
        return configVersionId;
    }

    public boolean isVerified() {
        return verified;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
