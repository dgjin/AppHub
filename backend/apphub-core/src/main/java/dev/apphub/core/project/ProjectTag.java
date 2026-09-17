package dev.apphub.core.project;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;

@Entity
@Table(name = "project_tags")
@IdClass(ProjectTag.Key.class)
public class ProjectTag {
    @Id
    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Id
    @Column(name = "tag_id", nullable = false, updatable = false)
    private Long tagId;

    protected ProjectTag() {
    }

    public ProjectTag(Long projectId, Long tagId) {
        this.projectId = projectId;
        this.tagId = tagId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getTagId() {
        return tagId;
    }

    public static final class Key implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private Long projectId;
        private Long tagId;

        public Key() {
        }

        public Key(Long projectId, Long tagId) {
            this.projectId = projectId;
            this.tagId = tagId;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(projectId, key.projectId)
                    && Objects.equals(tagId, key.tagId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(projectId, tagId);
        }
    }
}
