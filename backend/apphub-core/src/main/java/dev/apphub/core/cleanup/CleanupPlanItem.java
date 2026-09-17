package dev.apphub.core.cleanup;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;

/**
 * One measured candidate in a frozen plan. object_identity and state_digest are re-verified before any
 * deletion; the row itself never authorizes removal of an artifact or a live directory.
 */
@Entity
@Table(name = "cleanup_plan_items")
@IdClass(CleanupPlanItem.Key.class)
public class CleanupPlanItem {
    @Id
    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Id
    @Column(name = "plan_id", nullable = false, updatable = false)
    private Long planId;

    @Id
    @PositiveOrZero
    @Column(name = "item_no", nullable = false, updatable = false)
    private int itemNo;

    @NotBlank
    @Size(max = 64)
    @Column(name = "target", nullable = false, length = 64, updatable = false)
    private String target;

    @NotBlank
    @Size(max = 1024)
    @Column(name = "relative_path", nullable = false, length = 1024, updatable = false)
    private String relativePath;

    @Size(max = 256)
    @Column(name = "object_identity", length = 256, updatable = false)
    private String objectIdentity;

    @Pattern(regexp = "[a-f0-9]{64}")
    @Column(name = "state_digest", length = 64, updatable = false)
    private String stateDigest;

    @NotBlank
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "referenced_versions", nullable = false, columnDefinition = "json", updatable = false)
    private String referencedVersions;

    @PositiveOrZero
    @Column(name = "estimated_bytes", updatable = false)
    private Long estimatedBytes;

    @Size(max = 100)
    @Column(name = "error_code", length = 100, updatable = false)
    private String errorCode;

    protected CleanupPlanItem() {
    }

    public CleanupPlanItem(Long projectId, Long planId, int itemNo, String target, String relativePath,
                           String objectIdentity, String stateDigest, String referencedVersions,
                           Long estimatedBytes, String errorCode) {
        this.projectId = projectId;
        this.planId = planId;
        this.itemNo = itemNo;
        this.target = target;
        this.relativePath = relativePath;
        this.objectIdentity = objectIdentity;
        this.stateDigest = stateDigest;
        this.referencedVersions = referencedVersions;
        this.estimatedBytes = estimatedBytes;
        this.errorCode = errorCode;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getPlanId() {
        return planId;
    }

    public int getItemNo() {
        return itemNo;
    }

    public String getTarget() {
        return target;
    }

    public String getRelativePath() {
        return relativePath;
    }

    public String getObjectIdentity() {
        return objectIdentity;
    }

    public String getStateDigest() {
        return stateDigest;
    }

    public String getReferencedVersions() {
        return referencedVersions;
    }

    public Long getEstimatedBytes() {
        return estimatedBytes;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public static final class Key implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private Long projectId;
        private Long planId;
        private int itemNo;

        public Key() {
        }

        public Key(Long projectId, Long planId, int itemNo) {
            this.projectId = projectId;
            this.planId = planId;
            this.itemNo = itemNo;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(projectId, key.projectId)
                    && Objects.equals(planId, key.planId) && itemNo == key.itemNo;
        }

        @Override
        public int hashCode() {
            return Objects.hash(projectId, planId, itemNo);
        }
    }
}
