package dev.apphub.api.audit;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.error.DomainException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Administrator-only audit reads. The stored details are already redacted when written, so no secret value
 * or raw request body can be surfaced here; a polymorphic target id is informational and never authority.
 */
@Service
public class AuditQueryService {
    private static final int MAX_PAGE_SIZE = 100;

    private final JdbcTemplate jdbc;
    private final ActorService actors;

    public AuditQueryService(JdbcTemplate jdbc, ActorService actors) {
        this.jdbc = jdbc;
        this.actors = actors;
    }

    @Transactional(readOnly = true)
    public AuditPage list(int page, int size, Long projectId, Long actorId, String action, Instant from, Instant to) {
        actors.requireAdmin();
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE || (from != null && to != null && to.isBefore(from))) {
            throw new DomainException(400, "INVALID_REQUEST", "Invalid pagination or time range.");
        }
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> filters = new ArrayList<>();
        if (projectId != null) {
            where.append(" AND project_id = ?");
            filters.add(projectId);
        }
        if (actorId != null) {
            where.append(" AND actor_id = ?");
            filters.add(actorId);
        }
        if (action != null && !action.isBlank()) {
            where.append(" AND action = ?");
            filters.add(action);
        }
        if (from != null) {
            where.append(" AND created_at >= ?");
            filters.add(Timestamp.from(from));
        }
        if (to != null) {
            where.append(" AND created_at <= ?");
            filters.add(Timestamp.from(to));
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM audit_events" + where, Long.class,
                filters.toArray());
        List<Object> pageParameters = new ArrayList<>(filters);
        pageParameters.add(size);
        pageParameters.add(page * size);
        List<AuditEventView> items = jdbc.query("""
                        SELECT id, actor_id, project_id, action, target_type, target_id, outcome, details,
                               trace_id, created_at
                        FROM audit_events
                        """ + where + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                (row, index) -> new AuditEventView(Long.toString(row.getLong("id")),
                        nullableId(row.getObject("actor_id")),
                        nullableId(row.getObject("project_id")), row.getString("action"),
                        row.getString("target_type"), row.getString("target_id"), row.getString("outcome"),
                        row.getString("details"), row.getString("trace_id"),
                        row.getTimestamp("created_at").toInstant()),
                pageParameters.toArray());
        return new AuditPage(items, page, size, total == null ? 0 : total);
    }

    private static String nullableId(Object value) {
        return value == null ? null : value.toString();
    }

    public record AuditEventView(String id, String actorId, String projectId, String action, String targetType,
                                 String targetId, String outcome, String details, String traceId,
                                 Instant createdAt) {
    }

    public record AuditPage(List<AuditEventView> items, int page, int size, long total) {
    }
}
