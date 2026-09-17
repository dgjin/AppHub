package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.identity.UserRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectMember;
import dev.apphub.core.project.ProjectMemberCapability;
import dev.apphub.core.project.ProjectMemberCapabilityRepository;
import dev.apphub.core.project.ProjectMemberRepository;
import dev.apphub.core.project.ProjectRepository;
import jakarta.persistence.EntityManager;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/**
 * Project membership and capabilities. Only a current global administrator may grant membership, so a
 * member can never escalate themselves; capabilities are additionally checked against the granted role.
 */
@Service
public class MemberService {
    private static final Set<String> ROLES = Set.of("VIEWER", "OPERATOR", "MAINTAINER");
    private static final Set<String> CAPABILITIES = Set.of("SECRET_USE", "SECRET_MANAGE", "SECRET_REVEAL",
            "DEPLOY_NONPROD", "DEPLOY_PROD", "CLEANUP");
    private static final Set<String> OPERATOR_CAPABILITIES = Set.of("SECRET_USE");
    private static final Set<String> MAINTAINER_CAPABILITIES = CAPABILITIES;

    private final ProjectRepository projects;
    private final ProjectMemberRepository members;
    private final ProjectMemberCapabilityRepository capabilities;
    private final UserRepository users;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    public MemberService(ProjectRepository projects, ProjectMemberRepository members,
                         ProjectMemberCapabilityRepository capabilities, UserRepository users,
                         ProjectAuthorizationService authorization, ActorService actors, AuditService audit,
                         JdbcTemplate jdbc, EntityManager entityManager) {
        this.projects = projects;
        this.members = members;
        this.capabilities = capabilities;
        this.users = users;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
    }

    @Transactional(readOnly = true)
    public MemberList list(long projectId) {
        requireVisible(projectId);
        actors.requireAdmin();
        Project project = requireProject(projectId);
        return new MemberList(members.findByProjectIdOrderByUserId(projectId).stream()
                .map(this::view).toList(), project.getVersion());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Member put(long projectId, PutMemberRequest body, long expectedVersion, String traceId) {
        requireVisible(projectId);
        actors.requireAdmin();
        Project project = requireProject(projectId);
        if (project.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The member registry changed; reload it before saving.");
        }
        long userId = parseId(body.userId());
        users.findById(userId).filter(user -> user.isEnabled())
                .orElseThrow(() -> new DomainException(404, "USER_NOT_FOUND", "The user was not found."));
        if (!ROLES.contains(body.projectRole())) {
            throw new DomainException(400, "INVALID_REQUEST", "projectRole must be VIEWER, OPERATOR or MAINTAINER.");
        }
        List<String> requested = body.capabilities() == null ? List.of() : List.copyOf(body.capabilities());
        requireCompatible(body.projectRole(), requested);
        Long actorId = actors.currentUserId();
        ProjectMember member = members.findByProjectIdAndUserId(projectId, userId).orElse(null);
        if (member == null) {
            member = members.saveAndFlush(new ProjectMember(projectId, userId, body.projectRole()));
        } else if (!member.getProjectRole().equals(body.projectRole())) {
            member.setProjectRole(body.projectRole());
            members.saveAndFlush(member);
        }
        capabilities.deleteByMemberId(member.getId());
        capabilities.flush();
        for (String capability : requested) {
            capabilities.save(new ProjectMemberCapability(member.getId(), capability));
        }
        capabilities.flush();
        bumpRegistryVersion(projectId, expectedVersion);
        entityManager.clear();
        audit.record(actorId, projectId, "MEMBER_UPDATE", "MEMBER", Long.toString(userId), "SUCCESS",
                "role=" + body.projectRole() + "; capabilities=" + requested.size(), traceId);
        return view(members.findByProjectIdAndUserId(projectId, userId).orElseThrow());
    }

    /** Capabilities never outrank the role they hang off, so a viewer cannot be granted operational rights. */
    private static void requireCompatible(String role, List<String> requested) {
        for (String capability : requested) {
            if (!CAPABILITIES.contains(capability)) {
                throw new DomainException(400, "INVALID_REQUEST", "Unknown capability: " + capability);
            }
        }
        Set<String> allowed = switch (role) {
            case "VIEWER" -> Set.of();
            case "OPERATOR" -> OPERATOR_CAPABILITIES;
            default -> MAINTAINER_CAPABILITIES;
        };
        if (!allowed.containsAll(requested)) {
            throw new DomainException(409, "CAPABILITY_ROLE_MISMATCH",
                    "The granted role cannot hold every requested capability.");
        }
    }

    private void bumpRegistryVersion(long projectId, long expectedVersion) {
        int updated = jdbc.update("UPDATE projects SET version = version + 1 WHERE id = ? AND version = ?",
                projectId, expectedVersion);
        if (updated != 1) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The member registry changed; reload it before saving.");
        }
    }

    private Member view(ProjectMember member) {
        List<String> granted = capabilities.findByMemberId(member.getId()).stream()
                .map(ProjectMemberCapability::getCapability).sorted().toList();
        return new Member(member.getId().toString(), member.getProjectId().toString(),
                member.getUserId().toString(), member.getProjectRole(), granted, member.getVersion());
    }

    private void requireVisible(long projectId) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.VIEW);
    }

    private Project requireProject(long projectId) {
        return projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
    }

    private static long parseId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new DomainException(400, "INVALID_REQUEST", "userId must be a decimal identifier.");
        }
        return Long.parseLong(value);
    }

    public record PutMemberRequest(@NotNull String userId, @NotBlank String projectRole,
                                   @NotNull List<String> capabilities) {
    }

    public record Member(String id, String projectId, String userId, String projectRole,
                         List<String> capabilities, long version) {
    }

    public record MemberList(List<Member> items, long version) {
    }
}
