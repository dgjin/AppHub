package dev.apphub.core.script;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ProjectScriptRepository extends JpaRepository<ProjectScript, Long> {
    List<ProjectScript> findByProjectIdOrderByName(Long projectId);
}
