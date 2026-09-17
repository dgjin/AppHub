package dev.apphub.core.config;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProjectConfigRepository extends JpaRepository<ProjectConfig, Long> {
    Optional<ProjectConfig> findByProjectIdAndPathHash(Long projectId, String pathHash);

    List<ProjectConfig> findByProjectIdOrderById(Long projectId);
}
