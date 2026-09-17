package dev.apphub.core.legacy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface LegacyProjectMappingRepository extends JpaRepository<LegacyProjectMapping, Long> {
    List<LegacyProjectMapping> findByImportId(Long importId);
}
