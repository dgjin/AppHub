package dev.apphub.core.legacy;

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
 * Archived legacy record. The database pins verified to false, so an import can never masquerade as a
 * real, rollback-capable artifact or as verified history.
 */
@Entity
@Table(name = "legacy_records")
public class LegacyRecord {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "import_id", nullable = false, updatable = false)
    private Long importId;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @NotBlank
    @Size(max = 128)
    @Column(name = "source_record_id", nullable = false, length = 128, updatable = false)
    private String sourceRecordId;

    @Pattern(regexp = "[A-Z][A-Z0-9_]*")
    @Column(name = "kind", nullable = false, length = 32, updatable = false)
    private String kind;

    @JdbcTypeCode(SqlTypes.BIT)
    @Column(name = "verified", nullable = false)
    private boolean verified;

    @NotBlank
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "json", updatable = false)
    private String payload;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected LegacyRecord() {
    }

    public LegacyRecord(Long importId, Long projectId, String sourceRecordId, String kind, String payload) {
        this.importId = importId;
        this.projectId = projectId;
        this.sourceRecordId = sourceRecordId;
        this.kind = kind;
        this.payload = payload;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public Long getImportId() {
        return importId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public String getSourceRecordId() {
        return sourceRecordId;
    }

    public String getKind() {
        return kind;
    }

    public boolean isVerified() {
        return verified;
    }

    public String getPayload() {
        return payload;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
