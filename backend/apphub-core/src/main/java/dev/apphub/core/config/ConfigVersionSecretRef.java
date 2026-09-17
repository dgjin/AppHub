package dev.apphub.core.config;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;

/**
 * Binds one configuration field to an exact secret version. It never follows the secret head, so a later
 * secret rotation cannot silently change what a pinned configuration resolves to.
 */
@Entity
@Table(name = "config_version_secret_refs")
@IdClass(ConfigVersionSecretRef.Key.class)
public class ConfigVersionSecretRef {
    @Id
    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Id
    @Column(name = "config_version_id", nullable = false, updatable = false)
    private Long configVersionId;

    @Id
    @NotBlank
    @Size(max = 128)
    @Pattern(regexp = "[A-Za-z_][A-Za-z0-9_.-]*")
    @Column(name = "field_key", nullable = false, length = 128, updatable = false)
    private String fieldKey;

    @Column(name = "secret_id", nullable = false, updatable = false)
    private Long secretId;

    @Column(name = "secret_version_id", nullable = false, updatable = false)
    private Long secretVersionId;

    protected ConfigVersionSecretRef() {
    }

    public ConfigVersionSecretRef(Long projectId, Long configVersionId, String fieldKey, Long secretId,
                                  Long secretVersionId) {
        this.projectId = projectId;
        this.configVersionId = configVersionId;
        this.fieldKey = fieldKey;
        this.secretId = secretId;
        this.secretVersionId = secretVersionId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getConfigVersionId() {
        return configVersionId;
    }

    public String getFieldKey() {
        return fieldKey;
    }

    public Long getSecretId() {
        return secretId;
    }

    public Long getSecretVersionId() {
        return secretVersionId;
    }

    public static final class Key implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private Long projectId;
        private Long configVersionId;
        private String fieldKey;

        public Key() {
        }

        public Key(Long projectId, Long configVersionId, String fieldKey) {
            this.projectId = projectId;
            this.configVersionId = configVersionId;
            this.fieldKey = fieldKey;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(projectId, key.projectId)
                    && Objects.equals(configVersionId, key.configVersionId) && Objects.equals(fieldKey, key.fieldKey);
        }

        @Override
        public int hashCode() {
            return Objects.hash(projectId, configVersionId, fieldKey);
        }
    }
}
