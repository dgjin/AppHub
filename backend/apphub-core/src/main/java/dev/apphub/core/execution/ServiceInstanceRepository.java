package dev.apphub.core.execution;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ServiceInstanceRepository extends JpaRepository<ServiceInstance, Long> {

    /** Instances are only quiescent once stopped; unknown or unreachable still blocks archival. */
    @Query("select count(s) from ServiceInstance s where s.projectId = :projectId and s.status <> 'STOPPED'")
    long countNotStopped(@Param("projectId") Long projectId);

    /** Observation history of one project, newest first; the caller applies its own authorization first. */
    Page<ServiceInstance> findByProjectIdOrderByIdDesc(Long projectId, Pageable pageable);

    /**
     * The newest real probe observation of one target, so target views surface a measurement instead of
     * inventing one; an empty result means no probe has ever observed this target.
     */
    Optional<ServiceInstance> findFirstByProjectIdAndTargetIdAndHealthCheckedAtNotNullOrderByHealthCheckedAtDescIdDesc(
            Long projectId, Long targetId);
}
