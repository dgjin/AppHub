package dev.apphub.core.project;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.Pattern;

/** Membership is the only source of project scope; capabilities hang off this row. */
@Entity
@Table(name = "project_members")
public class ProjectMember {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Pattern(regexp = "VIEWER|OPERATOR|MAINTAINER")
    @Column(name = "project_role", nullable = false, length = 16)
    private String projectRole;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected ProjectMember() {
    }

    public ProjectMember(Long projectId, Long userId, String projectRole) {
        this.projectId = projectId;
        this.userId = userId;
        this.projectRole = projectRole;
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getUserId() {
        return userId;
    }

    public String getProjectRole() {
        return projectRole;
    }

    public Long getVersion() {
        return version;
    }

    public void setProjectRole(String projectRole) {
        this.projectRole = projectRole;
    }
}
