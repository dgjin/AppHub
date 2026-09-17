package dev.apphub.core.project;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface ProjectRootRepository extends JpaRepository<ProjectRoot, Long> {
    Page<ProjectRoot> findAll(Pageable pageable);

    Optional<ProjectRoot> findByPathHash(String pathHash);

    boolean existsByPathHash(String pathHash);

    /** The root registry is small and operator-managed; overlap checks need every canonical path. */
    @Query("select r.canonicalPath from ProjectRoot r")
    List<String> findAllCanonicalPaths();
}
