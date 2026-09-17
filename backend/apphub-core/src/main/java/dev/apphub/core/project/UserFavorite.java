package dev.apphub.core.project;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/** Favorites always belong to one user; there is no global favorite. */
@Entity
@Table(name = "user_favorites")
@IdClass(UserFavorite.Key.class)
public class UserFavorite {
    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Id
    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected UserFavorite() {
    }

    public UserFavorite(Long userId, Long projectId) {
        this.userId = userId;
        this.projectId = projectId;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getUserId() {
        return userId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public static final class Key implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private Long userId;
        private Long projectId;

        public Key() {
        }

        public Key(Long userId, Long projectId) {
            this.userId = userId;
            this.projectId = projectId;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(userId, key.userId)
                    && Objects.equals(projectId, key.projectId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(userId, projectId);
        }
    }
}
