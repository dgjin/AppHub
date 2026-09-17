package dev.apphub.core.config;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ConfigVersionRepository extends JpaRepository<ConfigVersion, Long> {
    List<ConfigVersion> findByProjectIdAndConfigIdOrderByVersionNoDesc(Long projectId, Long configId);

    Optional<ConfigVersion> findByProjectIdAndConfigIdAndId(Long projectId, Long configId, Long id);

    Optional<ConfigVersion> findFirstByProjectIdAndConfigIdOrderByVersionNoDesc(Long projectId, Long configId);
}
