package dev.apphub.core.project;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PortalCustomAppRepository extends JpaRepository<PortalCustomApp, Long> {
    /** Contract order for the shared list: newest first with the id as the stable tiebreaker. */
    Page<PortalCustomApp> findAllByOrderByCreatedAtDescIdDesc(Pageable pageable);

    Page<PortalCustomApp> findByCategoryOrderByCreatedAtDescIdDesc(String category, Pageable pageable);
}
