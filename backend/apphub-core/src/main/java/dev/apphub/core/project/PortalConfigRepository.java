package dev.apphub.core.project;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface PortalConfigRepository extends JpaRepository<PortalConfig, Long> {
    List<PortalConfig> findByPublishedTrueAndProjectIdIn(List<Long> projectIds);
}
