package dev.apphub.core.cleanup;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CleanupPlanItemRepository extends JpaRepository<CleanupPlanItem, CleanupPlanItem.Key> {
    List<CleanupPlanItem> findByProjectIdAndPlanIdOrderByItemNo(Long projectId, Long planId);
}
