package dev.apphub.core.release;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ReleaseRepository extends JpaRepository<Release, Long> {
    Optional<Release> findByTargetIdAndVersionLabel(Long targetId, String versionLabel);

    /** One release scoped to its own project and target, so a rollback cannot cross either boundary. */
    Optional<Release> findByProjectIdAndTargetIdAndId(Long projectId, Long targetId, Long id);
}
