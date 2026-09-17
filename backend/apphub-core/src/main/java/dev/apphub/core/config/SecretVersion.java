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

/**
 * Append-only secret version. Only ciphertext metadata is stored: the body lives in the controlled secret
 * store, and encryption_key_ref names a key rather than containing key material.
 */
@Entity
@Table(name = "secret_versions")
public class SecretVersion {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "secret_id", nullable = false, updatable = false)
    private Long secretId;

    @Positive
    @Column(name = "version_no", nullable = false, updatable = false)
    private long versionNo;

    @NotBlank
    @Size(max = 255)
    @Column(name = "storage_key", nullable = false, length = 255, updatable = false)
    private String storageKey;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "ciphertext_digest", nullable = false, length = 64, updatable = false)
    private String ciphertextDigest;

    @NotBlank
    @Size(max = 255)
    @Column(name = "encryption_key_ref", nullable = false, length = 255, updatable = false)
    private String encryptionKeyRef;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected SecretVersion() {
    }

    public SecretVersion(Long projectId, Long secretId, long versionNo, String storageKey, String ciphertextDigest,
                         String encryptionKeyRef, Long createdBy) {
        this.projectId = projectId;
        this.secretId = secretId;
        this.versionNo = versionNo;
        this.storageKey = storageKey;
        this.ciphertextDigest = ciphertextDigest;
        this.encryptionKeyRef = encryptionKeyRef;
        this.createdBy = createdBy;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getSecretId() {
        return secretId;
    }

    public long getVersionNo() {
        return versionNo;
    }

    public String getStorageKey() {
        return storageKey;
    }

    public String getCiphertextDigest() {
        return ciphertextDigest;
    }

    public String getEncryptionKeyRef() {
        return encryptionKeyRef;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
