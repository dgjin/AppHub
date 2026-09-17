package dev.apphub.core.release;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DeploymentRepository extends JpaRepository<Deployment, Long> {
    /**
     * In-flight deployments of one target. QUEUED counts because an enqueued deployment holds the target's
     * pipeline before the runner takes the execution lease; terminal and UNKNOWN rows do not.
     */
    @Query("SELECT COUNT(d) FROM Deployment d WHERE d.projectId = :projectId AND d.targetId = :targetId"
            + " AND d.status IN ('QUEUED', 'BUILDING', 'STARTING', 'VERIFYING')")
    long countActiveByTarget(@Param("projectId") Long projectId, @Param("targetId") Long targetId);

    /** Append-only history, newest first: a later row never rewrites an earlier attempt. */
    Page<Deployment> findByProjectIdOrderByIdDesc(Long projectId, Pageable pageable);

    Page<Deployment> findByProjectIdAndTargetIdOrderByIdDesc(Long projectId, Long targetId, Pageable pageable);
}
