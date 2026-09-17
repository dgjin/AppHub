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

/** One appended row per real portal open; rows are never rewritten or synthesized. */
@Entity
@Table(name = "portal_app_visits")
public class PortalVisit {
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
    @Column(name = "visited_at", nullable = false, updatable = false, columnDefinition = "datetime(6)")
    private Instant visitedAt;

    protected PortalVisit() {
    }

    /** Exactly one target is set, the same invariant the database CHECK enforces. */
    public static PortalVisit forProject(Long projectId, Long userId) {
        return new PortalVisit(projectId, null, userId);
    }

    public static PortalVisit forCustomApp(Long customAppId, Long userId) {
        return new PortalVisit(null, customAppId, userId);
    }

    private PortalVisit(Long projectId, Long customAppId, Long userId) {
        this.projectId = projectId;
        this.customAppId = customAppId;
        this.userId = userId;
        this.visitedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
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

    public Instant getVisitedAt() {
        return visitedAt;
    }
}
