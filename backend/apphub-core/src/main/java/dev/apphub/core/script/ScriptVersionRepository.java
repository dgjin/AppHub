package dev.apphub.core.script;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ScriptVersionRepository extends JpaRepository<ScriptVersion, Long> {
    List<ScriptVersion> findByProjectIdAndScriptIdOrderByVersionNoDesc(Long projectId, Long scriptId);

    Optional<ScriptVersion> findByProjectIdAndId(Long projectId, Long id);

    Optional<ScriptVersion> findByProjectIdAndScriptIdAndId(Long projectId, Long scriptId, Long id);

    Optional<ScriptVersion> findFirstByProjectIdAndScriptIdOrderByVersionNoDesc(Long projectId, Long scriptId);
}
