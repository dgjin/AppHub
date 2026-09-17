package dev.apphub.api.identity;

import dev.apphub.api.security.ActorService;
import dev.apphub.api.security.PasswordPolicy;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.identity.AppUser;
import dev.apphub.core.identity.UserRepository;
import java.util.List;
import java.util.Set;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserManagementService {
    private static final Set<String> SORT_FIELDS = Set.of("id", "username", "displayName", "createdAt");
    private final UserRepository users;
    private final ActorService actors;
    private final PasswordEncoder passwords;
    private final AuditService audit;
    private final JdbcTemplate jdbc;

    public UserManagementService(UserRepository users, ActorService actors, PasswordEncoder passwords,
                                 AuditService audit, JdbcTemplate jdbc) {
        this.users = users;
        this.actors = actors;
        this.passwords = passwords;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public UserPage list(int page, int size, String sort, String direction) {
        actors.requireAdmin();
        if (page < 0 || size < 1 || size > 100 || !SORT_FIELDS.contains(sort)
                || !("asc".equals(direction) || "desc".equals(direction))) {
            throw new DomainException(400, "INVALID_REQUEST", "Invalid pagination or sorting parameters.");
        }
        Sort order = Sort.by(Sort.Direction.fromString(direction), sort);
        if (!"id".equals(sort)) {
            order = order.and(Sort.by("id"));
        }
        var result = users.findAll(PageRequest.of(page, size, order));
        return new UserPage(result.getContent().stream().map(AdminUser::from).toList(), page, size, result.getTotalElements());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminUser create(CreateUserRequest input, String traceId) {
        lockAdministrators();
        actors.requireAdmin();
        if (!PasswordPolicy.isValid(input.password())) {
            throw new DomainException(400, "INVALID_REQUEST", "Password must contain 16 to 72 UTF-8 bytes.");
        }
        if (users.findByUsernameIgnoreCase(input.username()).isPresent()) {
            throw new DomainException(409, "USERNAME_EXISTS", "The username is already in use.");
        }
        AppUser user = users.saveAndFlush(new AppUser(input.username(), passwords.encode(input.password()),
                input.displayName(), input.globalRole()));
        audit.record(actors.currentUserId(), null, "USER_CREATE", "USER", user.getId().toString(),
                "SUCCESS", "Local account created.", traceId);
        return AdminUser.from(user);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminUser update(Long userId, UpdateUserRequest input, long expectedVersion, String traceId) {
        List<Long> admins = lockAdministrators();
        // Recheck the actor after acquiring locks, not using the role saved at login.
        actors.requireAdmin();
        jdbc.queryForList("SELECT id FROM app_users WHERE id = ? FOR UPDATE", Long.class, userId);
        AppUser user = users.findById(userId)
                .orElseThrow(() -> new DomainException(404, "USER_NOT_FOUND", "The user was not found."));
        if (user.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED", "The account changed; reload it before updating.");
        }
        boolean removesAdmin = user.isEnabled() && "ADMIN".equals(user.getGlobalRole())
                && (!input.enabled() || !"ADMIN".equals(input.globalRole()));
        if (removesAdmin && admins.size() <= 1) {
            throw new DomainException(409, "LAST_ADMIN", "At least one enabled administrator must remain.");
        }
        String beforeRole = user.getGlobalRole();
        boolean beforeEnabled = user.isEnabled();
        long beforeSessionVersion = user.getSessionVersion();
        Long actorId = actors.currentUserId();
        user.setEnabled(input.enabled());
        user.setGlobalRole(input.globalRole());
        users.flush();
        if (user.getSessionVersion() != beforeSessionVersion) {
            jdbc.update("DELETE FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", user.getUsername());
        }
        audit.record(actorId, null, "USER_UPDATE", "USER", userId.toString(), "SUCCESS",
                "enabled=" + beforeEnabled + "->" + user.isEnabled()
                        + "; role=" + beforeRole + "->" + user.getGlobalRole(), traceId);
        return AdminUser.from(user);
    }

    private List<Long> lockAdministrators() {
        // Every role/enabled write uses the same ordered, current-read lock set. READ COMMITTED
        // prevents a transaction waiting behind a demotion from counting an obsolete snapshot.
        return jdbc.queryForList("SELECT id FROM app_users WHERE global_role = 'ADMIN' AND enabled = b'1' ORDER BY id FOR UPDATE", Long.class);
    }

    public record UserPage(List<AdminUser> items, int page, int size, long total) { }
}
