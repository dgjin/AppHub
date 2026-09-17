package dev.apphub.core.project;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ProjectRepository extends JpaRepository<Project, Long> {

    Optional<Project> findByRootIdAndPathHash(Long rootId, String pathHash);

    boolean existsByRootIdAndPathHash(Long rootId, String pathHash);

    /**
     * Filtering, counting and authorization happen in one statement so an unauthorized project can never be
     * counted. Global administrators see every project without needing a fabricated membership row.
     */
    @Query("""
            select p from Project p
            where (:admin = true or exists (
                       select 1 from ProjectMember m where m.projectId = p.id and m.userId = :userId))
              and (:includeArchived = true or p.archived = false)
              and (:rootId is null or p.rootId = :rootId)
              and (:ecosystem is null or p.ecosystem = :ecosystem)
              and (:scanStatus is null or p.scanStatus = :scanStatus)
              and (:query is null or lower(p.name) like lower(concat('%', :query, '%')))
              and (:favoriteOnly = false or exists (
                       select 1 from UserFavorite f where f.projectId = p.id and f.userId = :userId))
            """)
    Page<Project> findAuthorized(@Param("userId") Long userId, @Param("admin") boolean admin,
                                 @Param("includeArchived") boolean includeArchived, @Param("rootId") Long rootId,
                                 @Param("ecosystem") String ecosystem, @Param("scanStatus") String scanStatus,
                                 @Param("query") String query, @Param("favoriteOnly") boolean favoriteOnly,
                                 Pageable pageable);
}
