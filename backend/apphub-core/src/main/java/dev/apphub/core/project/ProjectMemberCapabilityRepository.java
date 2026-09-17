package dev.apphub.core.project;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ProjectMemberCapabilityRepository
        extends JpaRepository<ProjectMemberCapability, ProjectMemberCapability.Key> {
    List<ProjectMemberCapability> findByMemberId(Long memberId);

    void deleteByMemberId(Long memberId);
}
