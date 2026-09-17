package dev.apphub.core.execution;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ExecutionJobRepository extends JpaRepository<ExecutionJob, Long> {

    /** Replay lookup for a canonical server-derived idempotency scope and key owned by one requester. */
    Optional<ExecutionJob> findByRequestedByAndIdempotencyScopeAndTypeAndIdempotencyKey(
            Long requestedBy, String idempotencyScope, String type, String idempotencyKey);

    /** Archiving must not silently abandon queued or running work. */
    @Query("select count(j) from ExecutionJob j where j.projectId = :projectId and j.status in ('QUEUED', 'RUNNING')")
    long countActiveForProject(@Param("projectId") Long projectId);

    /** The plan column is unique, so this is how a replay finds the single consuming job. */
    Optional<ExecutionJob> findByCleanupPlanId(Long cleanupPlanId);

    /** A script with in-flight work may not be archived out from under its pinned versions. */
    @Query("""
            select count(j) from ExecutionJob j
            where j.projectId = :projectId and j.scriptId = :scriptId and j.status in ('QUEUED', 'RUNNING')
            """)
    long countActiveForScript(@Param("projectId") Long projectId, @Param("scriptId") Long scriptId);

    /**
     * Filtering, counting and authorization happen in one statement so an unauthorized project's work can
     * never be counted or paged. Root scans carry no project id, so no membership row can ever match them and
     * they remain visible to administrators only.
     */
    @Query("""
            select j from ExecutionJob j
            where (:admin = true or exists (
                       select 1 from ProjectMember m where m.projectId = j.projectId and m.userId = :userId))
              and (:projectId is null or j.projectId = :projectId)
              and (:status is null or j.status = :status)
            """)
    Page<ExecutionJob> findAuthorized(@Param("userId") Long userId, @Param("admin") boolean admin,
                                      @Param("projectId") Long projectId, @Param("status") String status,
                                      Pageable pageable);
}
