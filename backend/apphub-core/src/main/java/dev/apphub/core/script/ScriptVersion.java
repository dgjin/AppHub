package dev.apphub.core.script;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Append-only executable definition. The database rejects every UPDATE and DELETE, so a change is a new
 * version and pinned jobs keep running their original definition. Never stores a secret body.
 */
@Entity
@Table(name = "script_versions")
public class ScriptVersion {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "script_id", nullable = false, updatable = false)
    private Long scriptId;

    @Positive
    @Column(name = "version_no", nullable = false, updatable = false)
    private long versionNo;

    @NotBlank
    @Size(max = 1024)
    @Column(name = "executable", nullable = false, length = 1024, updatable = false)
    private String executable;

    @NotBlank
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "args_template", nullable = false, columnDefinition = "json", updatable = false)
    private String argsTemplate;

    @NotBlank
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "parameter_schema", nullable = false, columnDefinition = "json", updatable = false)
    private String parameterSchema;

    @NotBlank
    @Size(max = 1024)
    @Column(name = "cwd_relative_path", nullable = false, length = 1024, updatable = false)
    private String cwdRelativePath;

    @Pattern(regexp = "COMMAND|SERVICE")
    @Column(name = "kind", nullable = false, length = 16, updatable = false)
    private String kind;

    @Pattern(regexp = "GENERAL|DEPLOY|CLEANUP")
    @Column(name = "sensitive_category", nullable = false, length = 16, updatable = false)
    private String sensitiveCategory;

    @Positive
    @Column(name = "timeout_seconds", nullable = false, updatable = false)
    private int timeoutSeconds;

    @Size(max = 1024)
    @Column(name = "source_file", length = 1024, updatable = false)
    private String sourceFile;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "manifest_digest", nullable = false, length = 64, updatable = false)
    private String manifestDigest;

    @NotBlank
    @Size(max = 255)
    @Column(name = "storage_key", nullable = false, length = 255, updatable = false)
    private String storageKey;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected ScriptVersion() {
    }

    public ScriptVersion(Long projectId, Long scriptId, long versionNo, String executable, String argsTemplate,
                         String parameterSchema, String cwdRelativePath, String kind, String sensitiveCategory,
                         int timeoutSeconds, String sourceFile, String manifestDigest, String storageKey,
                         Long createdBy) {
        this.projectId = projectId;
        this.scriptId = scriptId;
        this.versionNo = versionNo;
        this.executable = executable;
        this.argsTemplate = argsTemplate;
        this.parameterSchema = parameterSchema;
        this.cwdRelativePath = cwdRelativePath;
        this.kind = kind;
        this.sensitiveCategory = sensitiveCategory;
        this.timeoutSeconds = timeoutSeconds;
        this.sourceFile = sourceFile;
        this.manifestDigest = manifestDigest;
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

    public Long getScriptId() {
        return scriptId;
    }

    public long getVersionNo() {
        return versionNo;
    }

    public String getExecutable() {
        return executable;
    }

    public String getArgsTemplate() {
        return argsTemplate;
    }

    public String getParameterSchema() {
        return parameterSchema;
    }

    public String getCwdRelativePath() {
        return cwdRelativePath;
    }

    public String getKind() {
        return kind;
    }

    public String getSensitiveCategory() {
        return sensitiveCategory;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public String getSourceFile() {
        return sourceFile;
    }

    public String getManifestDigest() {
        return manifestDigest;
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

    /** Only for reads of an existing row; version resources are never rewritten in place. */
    @PositiveOrZero
    public long readableVersionNumber() {
        return versionNo;
    }
}
