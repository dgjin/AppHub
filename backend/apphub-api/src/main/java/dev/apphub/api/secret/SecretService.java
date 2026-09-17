package dev.apphub.api.secret;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.config.ProjectSecret;
import dev.apphub.core.config.ProjectSecretRepository;
import dev.apphub.core.config.SecretVersion;
import dev.apphub.core.config.SecretVersionRepository;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.secret.SecretStore;
import jakarta.persistence.EntityManager;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Secret lifecycle with strict separation of authority: reading metadata needs membership, changing values
 * needs SECRET_MANAGE, and only SECRET_REVEAL can return plaintext through an audited no-store endpoint.
 * The database stores references to immutable ciphertext versions, never key material or plaintext digests.
 */
@Service
public class SecretService {
    private static final int MAX_VALUE_BYTES = 65_536;
    private static final Set<String> PLACEHOLDERS = Set.of("changeme", "placeholder", "redacted", "replace_me");

    private final ProjectSecretRepository secrets;
    private final SecretVersionRepository versions;
    private final ProjectRepository projects;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final SecretStore store;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    public SecretService(ProjectSecretRepository secrets, SecretVersionRepository versions,
                         ProjectRepository projects, ProjectAuthorizationService authorization, ActorService actors,
                         AuditService audit, SecretStore store, JdbcTemplate jdbc, EntityManager entityManager) {
        this.secrets = secrets;
        this.versions = versions;
        this.projects = projects;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.store = store;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
    }

    /** Metadata only: never a value, ciphertext, storage key or plaintext digest. */
    @Transactional(readOnly = true)
    public SecretPage list(long projectId, int page, int size) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.VIEW);
        List<ProjectSecret> found = secrets.findByProjectIdOrderByName(projectId);
        int from = Math.min(Math.max(page, 0) * Math.max(size, 1), found.size());
        int to = Math.min(from + Math.max(size, 1), found.size());
        return new SecretPage(found.subList(from, to).stream().map(SecretService::meta).toList(),
                page, size, found.size());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SecretMeta put(long projectId, String secretName, PutSecret body, String traceId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.MANAGE_SECRET);
        requireName(secretName);
        requireProject(projectId);
        if (!Set.of("keep", "set", "delete").contains(body.op())) {
            throw new DomainException(400, "INVALID_REQUEST", "op must be keep, set or delete.");
        }
        ProjectSecret secret = secrets.findByProjectIdAndName(projectId, secretName).orElse(null);
        long current = secret == null ? 0 : secret.getVersion();
        if (body.baseVersion() != current) {
            throw new DomainException(409, "CONFLICT",
                    "The secret changed; reload it before saving (baseVersion does not match).");
        }
        if ("keep".equals(body.op())) {
            if (secret == null) {
                // Keeping an unknown name is a not-found, not an invitation to fabricate an entry.
                throw new DomainException(404, "SECRET_NOT_FOUND", "The secret was not found.");
            }
            return meta(secret);
        }
        if ("set".equals(body.op())) {
            char[] value = requireRealValue(body.value());
            try {
                if (secret == null) {
                    secret = secrets.saveAndFlush(new ProjectSecret(projectId, secretName));
                }
                long nextNumber = versions.findFirstByProjectIdAndSecretIdOrderByVersionNoDesc(projectId,
                        secret.getId()).map(latest -> latest.getVersionNo() + 1).orElse(1L);
                SecretStore.Stored stored = store.store(projectId, secret.getId(), nextNumber, value);
                SecretVersion version = versions.saveAndFlush(new SecretVersion(projectId, secret.getId(),
                        nextNumber, stored.storageKey(), stored.ciphertextDigest(), store.keyRef(), actorId));
                casHead(projectId, secret, version.getId(), false, current);
                audit.record(actorId, projectId, "SECRET_SET", "SECRET", secretName, "SUCCESS",
                        "Stored immutable secret version " + nextNumber + ".", traceId);
                return meta(requireSecret(projectId, secretName));
            } finally {
                java.util.Arrays.fill(value, '\0');
            }
        }
        if (secret == null) {
            throw new DomainException(404, "SECRET_NOT_FOUND", "The secret was not found.");
        }
        // Deletion is a logical head change: referenced history stays resolvable for pinned jobs.
        casHead(projectId, secret, secret.getCurrentVersionId(), true, current);
        audit.record(actorId, projectId, "SECRET_DELETE", "SECRET", secretName, "SUCCESS",
                "Logically deleted the secret head; history is retained.", traceId);
        return meta(requireSecret(projectId, secretName));
    }

    /** Audited, no-store plaintext access. The audit row is written before decryption. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Revealed reveal(long projectId, String secretName, RevealRequest body, String traceId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.REVEAL_SECRET);
        requireName(secretName);
        if (body.reason() == null || body.reason().isBlank()) {
            throw new DomainException(400, "INVALID_REQUEST", "A non-blank reason is required for a reveal.");
        }
        long versionId = parseId(body.secretVersionId());
        ProjectSecret secret = requireSecret(projectId, secretName);
        SecretVersion version = versions.findByProjectIdAndSecretIdAndId(projectId, secret.getId(), versionId)
                .orElseThrow(() -> new DomainException(404, "SECRET_VERSION_NOT_FOUND",
                        "The secret version does not belong to this secret."));
        // Fail closed: the redacted audit is persisted first, inside the same transaction as the decryption.
        audit.record(actorId, projectId, "SECRET_REVEAL", "SECRET", secretName, "SUCCESS",
                "Revealed one secret version after an explicit justification.", traceId);
        char[] value = store.load(version.getStorageKey(), projectId, secret.getId(), version.getVersionNo());
        try {
            return new Revealed(Long.toString(version.getId()), new String(value));
        } finally {
            java.util.Arrays.fill(value, '\0');
        }
    }

    private void casHead(long projectId, ProjectSecret secret, Long headVersionId, boolean deleted, long expected) {
        int updated = jdbc.update("""
                UPDATE project_secrets SET current_version_id = ?, deleted = ?, version = version + 1
                WHERE id = ? AND version = ?
                """, headVersionId, deleted, secret.getId(), expected);
        if (updated != 1) {
            throw new DomainException(409, "CONFLICT", "The secret changed concurrently; reload it first.");
        }
        entityManager.clear();
    }

    private char[] requireRealValue(String value) {
        if (value == null || value.isEmpty()) {
            throw new DomainException(400, "INVALID_REQUEST", "A set operation requires a real value.");
        }
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        if (trimmed.chars().allMatch(character -> character == '*') || PLACEHOLDERS.contains(trimmed)) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "A mask or placeholder is not a value; masks are never written back as secrets.");
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
            throw new DomainException(413, "CONTENT_TOO_LARGE", "A secret value is limited to 65536 bytes.");
        }
        return value.toCharArray();
    }

    private ProjectSecret requireSecret(long projectId, String name) {
        return secrets.findByProjectIdAndName(projectId, name)
                .orElseThrow(() -> new DomainException(404, "SECRET_NOT_FOUND", "The secret was not found."));
    }

    private void requireProject(long projectId) {
        projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
    }

    private static void requireName(String name) {
        if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}")) {
            throw new DomainException(400, "INVALID_REQUEST", "secretName must be a valid field name.");
        }
    }

    private static long parseId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new DomainException(400, "INVALID_REQUEST", "secretVersionId must be a decimal identifier.");
        }
        return Long.parseLong(value);
    }

    private static SecretMeta meta(ProjectSecret secret) {
        boolean deleted = secret.isDeleted();
        return new SecretMeta(Long.toString(secret.getId()), secret.getName(), secret.getVersion(),
                secret.getCurrentVersionId() == null ? null : secret.getCurrentVersionId().toString(),
                deleted ? "DELETED" : "SET");
    }

    public record PutSecret(long baseVersion, @NotBlank String op, String value) {
    }

    public record RevealRequest(@NotBlank String secretVersionId, @NotBlank @Size(max = 500) String reason) {
    }

    public record SecretMeta(String id, String name, long version, String currentVersionId, String state) {
    }

    public record SecretPage(List<SecretMeta> items, int page, int size, long total) {
    }

    public record Revealed(String secretVersionId, String value) {
    }
}
