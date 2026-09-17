package dev.apphub.core.project;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * One like per user and target; the two partial UNIQUE keys (one per target column, NULL never
 * participating) plus the target CHECK keep repeated likes idempotent at the database level.
 */
@Entity
@Table(name = "portal_app_likes")
public class PortalAppLike {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", updatable = false)
    private Long projectId;

    @Column(name = "custom_app_id", updatable = false)
    private Long customAppId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    protected PortalAppLike() {
    }

    /** Exactly one target is set, the same invariant the database CHECK enforces. */
    public static PortalAppLike forProject(Long projectId, Long userId) {
        return new PortalAppLike(projectId, null, userId);
    }

    public static PortalAppLike forCustomApp(Long customAppId, Long userId) {
        return new PortalAppLike(null, customAppId, userId);
    }

    private PortalAppLike(Long projectId, Long customAppId, Long userId) {
        this.projectId = projectId;
        this.customAppId = customAppId;
        this.userId = userId;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public Long getCustomAppId() {
        return customAppId;
    }

    public Long getUserId() {
        return userId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
