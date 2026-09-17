package dev.apphub.core.execution;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface DeploymentTargetRepository extends JpaRepository<DeploymentTarget, Long> {
    List<DeploymentTarget> findByProjectIdOrderByIdAsc(Long projectId);

    /**
     * Reads one target under a pessimistic row lock, so a deploy enqueue's busy check and the write it guards
     * cannot interleave with another enqueue for the same target.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM DeploymentTarget t WHERE t.id = :id")
    Optional<DeploymentTarget> findLockedById(@Param("id") Long id);
}
