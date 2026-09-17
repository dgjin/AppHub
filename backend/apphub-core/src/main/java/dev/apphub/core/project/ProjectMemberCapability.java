package dev.apphub.core.project;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import jakarta.validation.constraints.Pattern;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;

/** Sensitive capabilities are granted per membership and never implied by one another. */
@Entity
@Table(name = "project_member_capabilities")
@IdClass(ProjectMemberCapability.Key.class)
public class ProjectMemberCapability {
    @Id
    @Column(name = "member_id", nullable = false, updatable = false)
    private Long memberId;

    @Id
    @Pattern(regexp = "SECRET_USE|SECRET_MANAGE|SECRET_REVEAL|DEPLOY_NONPROD|DEPLOY_PROD|CLEANUP")
    @Column(name = "capability", nullable = false, length = 32, updatable = false)
    private String capability;

    protected ProjectMemberCapability() {
    }

    public ProjectMemberCapability(Long memberId, String capability) {
        this.memberId = memberId;
        this.capability = capability;
    }

    public Long getMemberId() {
        return memberId;
    }

    public String getCapability() {
        return capability;
    }

    public static final class Key implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private Long memberId;
        private String capability;

        public Key() {
        }

        public Key(Long memberId, String capability) {
            this.memberId = memberId;
            this.capability = capability;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(memberId, key.memberId)
                    && Objects.equals(capability, key.capability);
        }

        @Override
        public int hashCode() {
            return Objects.hash(memberId, capability);
        }
    }
}
