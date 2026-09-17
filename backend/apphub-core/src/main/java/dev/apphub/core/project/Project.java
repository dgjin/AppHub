package dev.apphub.core.project;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/** A discovered project inside one controlled root; relative_path is display metadata, never a locator. */
@Entity
@Table(name = "projects")
public class Project {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "root_id", nullable = false, updatable = false)
    private Long rootId;

    @NotBlank
    @Size(max = 200)
    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @NotBlank
    @Size(max = 1024)
    @Column(name = "relative_path", nullable = false, length = 1024, updatable = false)
    private String relativePath;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "path_hash", nullable = false, length = 64, updatable = false)
    private String pathHash;

    @Pattern(regexp = "NODE|JAVA|PYTHON|GO|RUST|OTHER|UNKNOWN")
    @Column(name = "ecosystem", nullable = false, length = 16, columnDefinition = "varchar(16) default 'UNKNOWN'")
    private String ecosystem = "UNKNOWN";

    @Size(max = 100)
    @Column(name = "framework", length = 100)
    private String framework;

    @Column(name = "description", nullable = false, length = 4000, columnDefinition = "varchar(4000) default ''")
    private String description = "";

    @Size(max = 100)
    @Column(name = "detected_version", length = 100)
    private String detectedVersion;

    @Size(max = 200)
    @Column(name = "git_branch", length = 200)
    private String gitBranch;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "archived", nullable = false)
    private boolean archived;

    @Pattern(regexp = "PENDING|SCANNING|SUCCEEDED|FAILED|UNKNOWN")
    @Column(name = "scan_status", nullable = false, length = 16, columnDefinition = "varchar(16) default 'PENDING'")
    private String scanStatus = "PENDING";

    @Column(name = "last_scanned_at")
    private Instant lastScannedAt;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected Project() {
    }

    public Project(Long rootId, String name, String relativePath, String pathHash) {
        this.rootId = rootId;
        this.name = name;
        this.relativePath = relativePath;
        this.pathHash = pathHash;
    }

    @PrePersist
    @PreUpdate
    private void normalizeNullableText() {
        if (description == null) {
            description = "";
        }
    }

    public Long getId() {
        return id;
    }

    public Long getRootId() {
        return rootId;
    }

    public String getName() {
        return name;
    }

    public String getRelativePath() {
        return relativePath;
    }

    public String getPathHash() {
        return pathHash;
    }

    public String getEcosystem() {
        return ecosystem;
    }

    public String getFramework() {
        return framework;
    }

    public String getDescription() {
        return description;
    }

    public String getDetectedVersion() {
        return detectedVersion;
    }

    public String getGitBranch() {
        return gitBranch;
    }

    public boolean isArchived() {
        return archived;
    }

    public String getScanStatus() {
        return scanStatus;
    }

    public Instant getLastScannedAt() {
        return lastScannedAt;
    }

    public Long getVersion() {
        return version;
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setEcosystem(String ecosystem) {
        this.ecosystem = ecosystem;
    }

    public void setFramework(String framework) {
        this.framework = framework;
    }

    public void setDescription(String description) {
        this.description = description == null ? "" : description;
    }

    public void setDetectedVersion(String detectedVersion) {
        this.detectedVersion = detectedVersion;
    }

    public void setGitBranch(String gitBranch) {
        this.gitBranch = gitBranch;
    }

    public void setArchived(boolean archived) {
        this.archived = archived;
    }

    public void setScanStatus(String scanStatus) {
        this.scanStatus = scanStatus;
    }

    public void setLastScannedAt(Instant lastScannedAt) {
        this.lastScannedAt = lastScannedAt;
    }
}
