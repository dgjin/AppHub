package dev.apphub.api.config;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.config.ConfigSnapshotStore;
import dev.apphub.core.config.ConfigVersion;
import dev.apphub.core.config.ConfigVersionRepository;
import dev.apphub.core.config.ConfigVersionSecretRef;
import dev.apphub.core.config.ConfigVersionSecretRefRepository;
import dev.apphub.core.config.ProjectConfig;
import dev.apphub.core.config.ProjectConfigRepository;
import dev.apphub.core.config.ProjectSecret;
import dev.apphub.core.config.ProjectSecretRepository;
import dev.apphub.core.config.SecretVersion;
import dev.apphub.core.config.SecretVersionRepository;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.RootPathPolicy;
import jakarta.persistence.EntityManager;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Immutable configuration versions. Omitted keys are kept, presents keys are set or deleted, and a change to
 * any secret reference needs SECRET_MANAGE while keeping one needs no secret grant at all. Values are
 * non-secret scalars only: a mask is never accepted as a value, and a secret reference pins an exact
 * same-project version instead of following the head.
 */
@Service
public class ConfigVersionService {
    private static final Set<String> PLACEHOLDERS = Set.of("changeme", "placeholder", "redacted", "replace_me");

    private final ProjectConfigRepository configs;
    private final ConfigVersionRepository versions;
    private final ConfigVersionSecretRefRepository references;
    private final ProjectSecretRepository secrets;
    private final SecretVersionRepository secretVersions;
    private final ProjectRepository projects;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final ConfigSnapshotStore store;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final ObjectMapper json;

    public ConfigVersionService(ProjectConfigRepository configs, ConfigVersionRepository versions,
                                ConfigVersionSecretRefRepository references, ProjectSecretRepository secrets,
                                SecretVersionRepository secretVersions, ProjectRepository projects,
                                ProjectAuthorizationService authorization, ActorService actors, AuditService audit,
                                ConfigSnapshotStore store, JdbcTemplate jdbc, EntityManager entityManager,
                                ObjectMapper json) {
        this.configs = configs;
        this.versions = versions;
        this.references = references;
        this.secrets = secrets;
        this.secretVersions = secretVersions;
        this.projects = projects;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.store = store;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ConfigVersionView create(long projectId, CreateConfigVersionRequest body, String traceId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.EDIT);
        requireProject(projectId);
        String relativePath = requireRelativePath(body.relativePath());
        long expectedVersion = body.baseVersion();
        boolean changesReferences = body.secrets().values().stream()
                .anyMatch(change -> !"keep".equals(change.op()));
        if (changesReferences) {
            authorization.require(actorId, projectId, ProjectAction.MANAGE_SECRET);
        }

        ProjectConfig config = configs.findByProjectIdAndPathHash(projectId, RootPathPolicy.sha256(relativePath))
                .orElse(null);
        long currentVersion = config == null ? 0 : config.getVersion();
        if (expectedVersion != currentVersion) {
            throw new DomainException(409, "CONFLICT",
                    "The configuration changed; reload it before saving (baseVersion does not match).");
        }
        Snapshot previous = config == null ? Snapshot.empty() : loadSnapshot(projectId, config);
        Snapshot resolved = resolve(projectId, previous, body);
        if (resolved.sameAs(previous) && config != null) {
            throw new DomainException(409, "CONFLICT", "The submission changes nothing; no version was created.");
        }

        String snapshotJson = canonicalJson(resolved);
        String digest = ConfigSnapshotStore.digestOf(snapshotJson);
        if (config == null) {
            config = configs.saveAndFlush(new ProjectConfig(projectId, relativePath,
                    RootPathPolicy.sha256(relativePath)));
        }
        long nextNumber = versions.findFirstByProjectIdAndConfigIdOrderByVersionNoDesc(projectId, config.getId())
                .map(latest -> latest.getVersionNo() + 1).orElse(1L);
        String storageKey = store.store(projectId, config.getId(), nextNumber, snapshotJson);
        ConfigVersion version = versions.saveAndFlush(new ConfigVersion(projectId, config.getId(), nextNumber,
                digest, storageKey, actorId));
        for (Map.Entry<String, Long> reference : resolved.secrets().entrySet()) {
            Long secretId = secrets.findByProjectIdAndName(projectId, reference.getKey()).orElseThrow().getId();
            references.save(new ConfigVersionSecretRef(projectId, version.getId(), reference.getKey(), secretId,
                    reference.getValue()));
        }
        references.flush();
        pinHead(config, version.getId(), expectedVersion);
        audit.record(actorId, projectId, "CONFIG_VERSION_CREATE", "CONFIG", relativePath, "SUCCESS",
                "Created immutable configuration version " + nextNumber + " (fields=" + resolved.fields().size()
                        + ", secrets=" + resolved.secrets().size() + ").", traceId);
        return view(requireVersion(projectId, config.getId(), version.getId()), relativePath);
    }

    @Transactional(readOnly = true)
    public ConfigVersionPage list(long projectId, String relativePath, int page, int size) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.VIEW);
        String ordinaryPath = requireRelativePath(relativePath);
        ProjectConfig config = configs.findByProjectIdAndPathHash(projectId, RootPathPolicy.sha256(ordinaryPath))
                .orElseThrow(() -> new DomainException(404, "CONFIG_NOT_FOUND",
                        "No configuration exists at that path."));
        List<ConfigVersion> found = versions.findByProjectIdAndConfigIdOrderByVersionNoDesc(projectId, config.getId());
        int from = Math.min(Math.max(page, 0) * Math.max(size, 1), found.size());
        int to = Math.min(from + Math.max(size, 1), found.size());
        return new ConfigVersionPage(found.subList(from, to).stream().map(item -> view(item, ordinaryPath)).toList(),
                page, size, found.size(), Long.toString(config.getId()),
                config.getCurrentVersionId() == null ? null : config.getCurrentVersionId().toString(),
                config.getVersion());
    }

    @Transactional(readOnly = true)
    public ConfigVersionView get(long projectId, long configVersionId) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.VIEW);
        ConfigVersion version = versions.findById(configVersionId)
                .orElseThrow(() -> new DomainException(404, "CONFIG_VERSION_NOT_FOUND",
                        "The configuration version was not found."));
        if (!version.getProjectId().equals(projectId)) {
            throw new DomainException(404, "CONFIG_VERSION_NOT_FOUND", "The configuration version was not found.");
        }
        ProjectConfig config = configs.findById(version.getConfigId()).orElseThrow();
        return view(version, config.getRelativePath());
    }

    /** Applies keep/set/delete onto the previous snapshot, refusing conversions and masks. */
    private Snapshot resolve(long projectId, Snapshot previous, CreateConfigVersionRequest body) {
        Map<String, Object> fields = new TreeMap<>(previous.fields());
        Map<String, Long> secrets = new TreeMap<>(previous.secrets());
        Set<String> touched = new LinkedHashSet<>(body.fields().keySet());
        touched.retainAll(body.secrets().keySet());
        if (!touched.isEmpty()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "A key cannot be an ordinary field and a secret reference at the same time: " + touched);
        }
        for (Map.Entry<String, FieldChange> entry : body.fields().entrySet()) {
            String key = requireFieldName(entry.getKey());
            FieldChange change = entry.getValue();
            switch (change.op()) {
                case "keep" -> {
                    if (!fields.containsKey(key)) {
                        throw new DomainException(400, "INVALID_REQUEST", "keep of a missing field: " + key);
                    }
                }
                case "set" -> {
                    if (previous.secrets().containsKey(key)) {
                        throw new DomainException(400, "INVALID_REQUEST",
                                "A secret reference cannot be converted into an ordinary field: " + key);
                    }
                    fields.put(key, requirePlainValue(key, change.value()));
                }
                case "delete" -> fields.remove(key);
                default -> throw new DomainException(400, "INVALID_REQUEST", "op must be keep, set or delete.");
            }
        }
        for (Map.Entry<String, SecretReferenceChange> entry : body.secrets().entrySet()) {
            String key = requireFieldName(entry.getKey());
            SecretReferenceChange change = entry.getValue();
            if (previous.fields().containsKey(key)) {
                throw new DomainException(400, "INVALID_REQUEST",
                        "An ordinary field cannot be converted into a secret reference: " + key);
            }
            if (fields.containsKey(key)) {
                throw new DomainException(400, "INVALID_REQUEST",
                        "A secret key cannot also be an ordinary field: " + key);
            }
            switch (change.op()) {
                case "keep" -> {
                    if (!secrets.containsKey(key)) {
                        throw new DomainException(400, "INVALID_REQUEST",
                                "keep of a missing secret reference: " + key);
                    }
                }
                case "set" -> secrets.put(key, requireAvailableSecretVersion(projectId, key, change.secretVersionId()));
                case "delete" -> secrets.remove(key);
                default -> throw new DomainException(400, "INVALID_REQUEST", "op must be keep, set or delete.");
            }
        }
        return new Snapshot(fields, secrets);
    }

    /** A reference must point at an exact same-project version of a secret whose head is still live. */
    private long requireAvailableSecretVersion(long projectId, String key, String secretVersionId) {
        long versionId;
        try {
            versionId = Long.parseLong(secretVersionId);
        } catch (NumberFormatException malformed) {
            throw new DomainException(400, "INVALID_REQUEST", "secretVersionId must be a decimal identifier.");
        }
        ProjectSecret secret = secrets.findByProjectIdAndName(projectId, key)
                .orElseThrow(() -> new DomainException(404, "SECRET_NOT_FOUND",
                        "The referenced secret does not exist in this project."));
        if (secret.isDeleted()) {
            throw new DomainException(409, "SECRET_DELETED",
                    "A new reference cannot be made to a logically deleted secret.");
        }
        SecretVersion version = secretVersions.findByProjectIdAndSecretIdAndId(projectId, secret.getId(), versionId)
                .orElseThrow(() -> new DomainException(404, "SECRET_VERSION_NOT_FOUND",
                        "The referenced secret version does not belong to this secret."));
        return version.getId();
    }

    private Object requirePlainValue(String key, Object value) {
        if (value == null || value instanceof Map || value instanceof List) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Only string, number or boolean values are accepted for " + key + ".");
        }
        if (value instanceof String text) {
            String trimmed = text.trim().toLowerCase(Locale.ROOT);
            if (trimmed.chars().allMatch(character -> character == '*') || PLACEHOLDERS.contains(trimmed)) {
                throw new DomainException(400, "INVALID_REQUEST",
                        "A mask or placeholder is never accepted as an ordinary value: " + key);
            }
        }
        return value;
    }

    private String canonicalJson(Snapshot snapshot) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("fields", snapshot.fields());
        Map<String, String> secretIds = new LinkedHashMap<>();
        snapshot.secrets().forEach((key, value) -> secretIds.put(key, Long.toString(value)));
        canonical.put("secrets", secretIds);
        return json.writeValueAsString(canonical);
    }

    private Snapshot loadSnapshot(long projectId, ProjectConfig config) {
        if (config.getCurrentVersionId() == null) {
            return Snapshot.empty();
        }
        ConfigVersion current = versions.findByProjectIdAndConfigIdAndId(projectId, config.getId(),
                config.getCurrentVersionId()).orElseThrow();
        JsonNode snapshot = json.readTree(store.load(current.getStorageKey()));
        Map<String, Object> fields = new TreeMap<>();
        JsonNode storedFields = snapshot.path("fields");
        for (String name : storedFields.propertyNames()) {
            fields.put(name, plainValue(storedFields.get(name)));
        }
        Map<String, Long> secrets = new TreeMap<>();
        JsonNode storedSecrets = snapshot.path("secrets");
        for (String name : storedSecrets.propertyNames()) {
            secrets.put(name, Long.parseLong(storedSecrets.get(name).asText()));
        }
        return new Snapshot(fields, secrets);
    }

    private static Object plainValue(JsonNode node) {
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isNumber()) {
            return node.numberValue();
        }
        return node.asText();
    }

    private void pinHead(ProjectConfig config, long versionId, long expectedVersion) {
        int updated = jdbc.update("""
                UPDATE project_configs SET current_version_id = ?, version = version + 1
                WHERE id = ? AND version = ?
                """, versionId, config.getId(), expectedVersion);
        if (updated != 1) {
            throw new DomainException(409, "CONFLICT", "The configuration changed concurrently; reload it.");
        }
        entityManager.clear();
    }

    private ConfigVersion requireVersion(long projectId, long configId, long versionId) {
        return versions.findByProjectIdAndConfigIdAndId(projectId, configId, versionId).orElseThrow();
    }

    private ConfigVersionView view(ConfigVersion version, String relativePath) {
        JsonNode snapshot = json.readTree(store.load(version.getStorageKey()));
        Map<String, Object> fields = new TreeMap<>();
        JsonNode storedFields = snapshot.path("fields");
        for (String name : storedFields.propertyNames()) {
            fields.put(name, plainValue(storedFields.get(name)));
        }
        Map<String, SecretState> secretStates = new TreeMap<>();
        JsonNode storedSecrets = snapshot.path("secrets");
        for (String name : storedSecrets.propertyNames()) {
            secretStates.put(name, new SecretState("SET", storedSecrets.get(name).asText()));
        }
        return new ConfigVersionView(Long.toString(version.getId()), version.getProjectId().toString(),
                version.getConfigId().toString(), version.getVersionNo(), relativePath, fields, secretStates,
                "sha256:" + version.getContentDigest(), version.getCreatedAt());
    }

    private void requireProject(long projectId) {
        projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
    }

    private static String requireRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank() || relativePath.length() > 1024
                || !relativePath.matches("^(?!/)(?![A-Za-z]:)(?!.*(?:^|/)\\.\\.(?:/|$))[^\\\\\\u0000]+$")) {
            throw new DomainException(400, "INVALID_PATH",
                    "relativePath must be a canonical root-relative POSIX path without traversal.");
        }
        return relativePath;
    }

    private static String requireFieldName(String key) {
        if (key == null || !key.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}")) {
            throw new DomainException(400, "INVALID_REQUEST", "Invalid field name.");
        }
        return key;
    }

    private record Snapshot(Map<String, Object> fields, Map<String, Long> secrets) {
        static Snapshot empty() {
            return new Snapshot(new TreeMap<>(), new TreeMap<>());
        }

        boolean sameAs(Snapshot other) {
            return fields.equals(other.fields) && secrets.equals(other.secrets);
        }
    }

    public record FieldChange(@NotBlank String op, Object value) {
    }

    public record SecretReferenceChange(@NotBlank String op, String secretVersionId) {
    }

    public record CreateConfigVersionRequest(@NotBlank String relativePath, long baseVersion,
                                             @NotNull Map<String, FieldChange> fields,
                                             @NotNull Map<String, SecretReferenceChange> secrets) {
    }

    public record SecretState(String state, String secretVersionId) {
    }

    public record ConfigVersionView(String id, String projectId, String configId, long versionNo,
                                    String relativePath, Map<String, Object> fields,
                                    Map<String, SecretState> secrets, String contentDigest, Instant createdAt) {
    }

    public record ConfigVersionPage(List<ConfigVersionView> items, int page, int size, long total, String configId,
                                    String currentVersionId, long version) {
    }
}
