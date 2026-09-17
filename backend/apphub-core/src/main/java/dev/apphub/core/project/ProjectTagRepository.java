package dev.apphub.core.project;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ProjectTagRepository extends JpaRepository<ProjectTag, ProjectTag.Key> {
    List<ProjectTag> findByProjectId(Long projectId);

    void deleteByProjectId(Long projectId);
}
