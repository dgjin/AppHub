package dev.apphub.core.project;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface PortalVisitRepository extends JpaRepository<PortalVisit, Long> {
    /** The caller's own visits: per-target counts and last visit are derived from these rows. */
    List<PortalVisit> findByUserId(Long userId);

    /** Real totals for the requested visible targets in one statement; never seeded or synthesized. */
    @Query("""
            select v.projectId as targetId, count(v) as visitCount
            from PortalVisit v
            where v.projectId in :targetIds
            group by v.projectId
            """)
    List<TargetVisitTotal> countByProjectIds(@Param("targetIds") Collection<Long> targetIds);

    @Query("""
            select v.customAppId as targetId, count(v) as visitCount
            from PortalVisit v
            where v.customAppId in :targetIds
            group by v.customAppId
            """)
    List<TargetVisitTotal> countByCustomAppIds(@Param("targetIds") Collection<Long> targetIds);

    interface TargetVisitTotal {
        Long getTargetId();

        long getVisitCount();
    }
}
