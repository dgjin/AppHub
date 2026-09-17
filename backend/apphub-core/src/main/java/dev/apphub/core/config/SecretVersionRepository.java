package dev.apphub.core.config;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SecretVersionRepository extends JpaRepository<SecretVersion, Long> {
    List<SecretVersion> findByProjectIdAndSecretIdOrderByVersionNoDesc(Long projectId, Long secretId);

    Optional<SecretVersion> findByProjectIdAndSecretIdAndId(Long projectId, Long secretId, Long id);

    Optional<SecretVersion> findFirstByProjectIdAndSecretIdOrderByVersionNoDesc(Long projectId, Long secretId);
}
