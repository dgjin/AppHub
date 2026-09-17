package dev.apphub.core.config;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProjectSecretRepository extends JpaRepository<ProjectSecret, Long> {
    Optional<ProjectSecret> findByProjectIdAndName(Long projectId, String name);

    List<ProjectSecret> findByProjectIdOrderByName(Long projectId);
}
