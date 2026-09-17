package dev.apphub.core.config;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ConfigVersionSecretRefRepository
        extends JpaRepository<ConfigVersionSecretRef, ConfigVersionSecretRef.Key> {
    List<ConfigVersionSecretRef> findByProjectIdAndConfigVersionId(Long projectId, Long configVersionId);
}
