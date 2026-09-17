package dev.apphub.core.audit;

import dev.apphub.core.identity.AppUser;
import dev.apphub.core.identity.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditService {
    private final AuditRepository auditRepository;
    private final UserRepository userRepository;

    public AuditService(AuditRepository auditRepository, UserRepository userRepository) {
        this.auditRepository = auditRepository;
        this.userRepository = userRepository;
    }

    /**
     * Persist in the caller's transaction, or open one for standalone security events.
     * The caller supplies only redacted details (at most 4096 characters), never raw
     * passwords, tokens, configuration content or environment variables. No input is logged.
     * Persistence failures propagate rather than silently losing an audit event.
     */
    @Transactional
    public void record(Long actorId, Long projectId, String action, String targetType,
                       String targetId, String outcome, String details, String traceId) {
        AppUser actor = actorId == null ? null : userRepository.getReferenceById(actorId);
        auditRepository.save(new AuditEvent(actor, projectId, action, targetType,
                targetId, outcome, details, traceId));
    }
}
