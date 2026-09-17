package dev.apphub.core.cleanup;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface CleanupPlanRepository extends JpaRepository<CleanupPlan, Long> {
    List<CleanupPlan> findByProjectIdOrderById(Long projectId);

    Optional<CleanupPlan> findByIdAndProjectId(Long id, Long projectId);
}
