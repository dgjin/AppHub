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

/** Explicit administrator-approved mapping from one legacy project record to one real project. */
@Entity
@Table(name = "legacy_project_mappings")
public class LegacyProjectMapping {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "import_id", nullable = false, updatable = false)
    private Long importId;

    @NotBlank
    @Size(max = 128)
    @Column(name = "source_project_id", nullable = false, length = 128, updatable = false)
    private String sourceProjectId;

    @NotBlank
    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "source_path_hash", nullable = false, length = 64, updatable = false)
    private String sourcePathHash;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    protected LegacyProjectMapping() {
    }

    public LegacyProjectMapping(Long importId, String sourceProjectId, String sourcePathHash, Long projectId) {
        this.importId = importId;
        this.sourceProjectId = sourceProjectId;
        this.sourcePathHash = sourcePathHash;
        this.projectId = projectId;
    }

    public Long getId() {
        return id;
    }

    public Long getImportId() {
        return importId;
    }

    public String getSourceProjectId() {
        return sourceProjectId;
    }

    public String getSourcePathHash() {
        return sourcePathHash;
    }

    public Long getProjectId() {
        return projectId;
    }
}
