package dev.apphub.core.project;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PortalAppLikeRepository extends JpaRepository<PortalAppLike, Long> {
    /** The caller's own likes: likedByMe is set membership, never a per-target query. */
    List<PortalAppLike> findByUserId(Long userId);

    Optional<PortalAppLike> findByProjectIdAndUserId(Long projectId, Long userId);

    Optional<PortalAppLike> findByCustomAppIdAndUserId(Long customAppId, Long userId);

    /** Real total across users for one target; never fabricated. */
    long countByProjectId(Long projectId);

    long countByCustomAppId(Long customAppId);

    /** Real totals for the requested visible targets in one statement; never fabricated. */
    @Query("""
            select l.projectId as targetId, count(l) as likeCount
            from PortalAppLike l
            where l.projectId in :targetIds
            group by l.projectId
            """)
    List<TargetLikeTotal> countByProjectIds(@Param("targetIds") Collection<Long> targetIds);

    @Query("""
            select l.customAppId as targetId, count(l) as likeCount
            from PortalAppLike l
            where l.customAppId in :targetIds
            group by l.customAppId
            """)
    List<TargetLikeTotal> countByCustomAppIds(@Param("targetIds") Collection<Long> targetIds);

    void deleteByProjectIdAndUserId(Long projectId, Long userId);

    void deleteByCustomAppIdAndUserId(Long customAppId, Long userId);

    interface TargetLikeTotal {
        Long getTargetId();

        long getLikeCount();
    }
}
