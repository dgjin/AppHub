package dev.apphub.core.legacy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** One idempotent import batch, keyed by the digest of the exported source it was built from. */
@Entity
@Table(name = "legacy_imports")
public class LegacyImport {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "source_digest", nullable = false, unique = true, length = 64, updatable = false)
    private String sourceDigest;

    @Column(name = "requested_by", nullable = false, updatable = false)
    private Long requestedBy;

    @Pattern(regexp = "SUCCEEDED|PARTIAL|FAILED")
    @Column(name = "status", nullable = false, length = 16)
    private String status;

    // The summary evolves as a bounded import is replayed or resumed, so it must stay updatable.
    @NotBlank
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "summary", nullable = false, columnDefinition = "json")
    private String summary;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected LegacyImport() {
    }

    public LegacyImport(String sourceDigest, Long requestedBy, String status, String summary) {
        this.sourceDigest = sourceDigest;
        this.requestedBy = requestedBy;
        this.status = status;
        this.summary = summary;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    /** Batch status and summary advance as a bounded import is replayed or resumed. */
    public void updateOutcome(String status, String summary) {
        this.status = status;
        this.summary = summary;
    }

    public Long getId() {
        return id;
    }

    public String getSourceDigest() {
        return sourceDigest;
    }

    public Long getRequestedBy() {
        return requestedBy;
    }

    public String getStatus() {
        return status;
    }

    public String getSummary() {
        return summary;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
