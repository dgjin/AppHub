package dev.apphub.api.legacy;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.identity.UserRepository;
import dev.apphub.core.legacy.LegacyImport;
import dev.apphub.core.legacy.LegacyImportRepository;
import dev.apphub.core.legacy.LegacyProjectMapping;
import dev.apphub.core.legacy.LegacyProjectMappingRepository;
import dev.apphub.core.legacy.LegacyRecord;
import dev.apphub.core.legacy.LegacyRecordRepository;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.ProjectRootRepository;
import dev.apphub.core.project.RootPathPolicy;
import dev.apphub.core.project.UserFavorite;
import dev.apphub.core.project.UserFavoriteRepository;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Validates and archives a pre-staged legacy package. Nothing here creates an executable script, a trusted
 * release or a project: imported state is only legacy-unverified archive rows plus explicitly owned
 * favorites, and a missing or ambiguous value is reported rather than invented.
 */
@Service
public class LegacyImportService {
    private static final String DIGEST_PATTERN = "^sha256:[a-f0-9]{64}$";
    private static final Map<String, Integer> KIND_ORDER = Map.of("PROJECT", 0, "SCRIPT", 1, "DEPLOYMENT", 2,
            "FAVORITE", 3);
    private static final Map<String, String> ENVIRONMENTS = Map.of(
            "development", "DEVELOPMENT", "staging", "STAGING", "production", "PRODUCTION");
    private static final Map<String, String> ABBREVIATED_ENVIRONMENTS = Map.of("dev", "DEVELOPMENT",
            "prod", "PRODUCTION");

    private final LegacyPackageStore packages;
    private final LegacyImportRepository imports;
    private final LegacyProjectMappingRepository mappings;
    private final LegacyRecordRepository records;
    private final ProjectRepository projects;
    private final ProjectRootRepository roots;
    private final UserFavoriteRepository favorites;
    private final UserRepository users;
    private final ActorService actors;
    private final AuditService audit;
    private final ObjectMapper json;
    private final ImportProperties properties;

    public LegacyImportService(LegacyPackageStore packages, LegacyImportRepository imports,
                               LegacyProjectMappingRepository mappings, LegacyRecordRepository records,
                               ProjectRepository projects, ProjectRootRepository roots,
                               UserFavoriteRepository favorites, UserRepository users, ActorService actors,
                               AuditService audit, ObjectMapper json, ImportProperties properties) {
        this.packages = packages;
        this.imports = imports;
        this.mappings = mappings;
        this.records = records;
        this.projects = projects;
        this.roots = roots;
        this.favorites = favorites;
        this.users = users;
        this.actors = actors;
        this.audit = audit;
        this.json = json;
        this.properties = properties;
    }

    @Transactional(readOnly = true)
    public Preview preview(ImportRequest request) {
        actors.requireAdmin();
        LegacyPackageStore.LegacyPackage staged = requireMatchingPackage(request);
        Analysis analysis = analyze(staged.records(), request, Map.of(), null);
        return new Preview(request.sourceDigest(), !analysis.blocked, analysis.counts(), analysis.issues);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result importPackage(ImportRequest request, String idempotencyKey, String traceId) {
        actors.requireAdmin();
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters of A-Z, a-z, 0-9, dot, underscore, colon or dash.");
        }
        LegacyPackageStore.LegacyPackage staged = requireMatchingPackage(request);
        Long actorId = actors.currentUserId();
        String requestHash = requestHash(request, idempotencyKey, actorId);
        LegacyImport batch = imports.findBySourceDigest(hexOf(request.sourceDigest())).orElse(null);
        Map<String, Resolved> prior = new LinkedHashMap<>();
        Counts carried = Counts.empty();
        List<Issue> carriedIssues = new ArrayList<>();
        String checkpoint = null;
        if (batch != null) {
            StoredSummary stored = readSummary(batch);
            if (stored.requestHash() == null || !stored.requestHash().equals(requestHash)) {
                throw new DomainException(409, "CONFLICT",
                        "The package digest was already imported for a different request.");
            }
            if (request.resumeAfter() == null) {
                return stored.asResult(batch);
            }
            if (!request.resumeAfter().equals(stored.checkpoint())) {
                throw new DomainException(409, "CONFLICT", "resumeAfter does not match this batch checkpoint.");
            }
            carried = stored.counts();
            carriedIssues.addAll(stored.issues());
            checkpoint = stored.checkpoint();
            for (LegacyProjectMapping existing : mappings.findByImportId(batch.getId())) {
                prior.put(existing.getSourceProjectId(), new Resolved(existing.getProjectId(), null));
            }
        } else {
            batch = imports.saveAndFlush(new LegacyImport(hexOf(request.sourceDigest()), actorId, "FAILED", "{}"));
        }

        List<JsonNode> ordered = orderedRecords(staged.records());
        int start = startIndex(ordered, checkpoint);
        int end = Math.min(start + request.batchSize(), ordered.size());
        List<JsonNode> slice = ordered.subList(start, end);
        boolean wholePackage = start == 0 && end == ordered.size();
        Analysis analysis = analyze(staged.records(), request, prior, wholePackage ? null : slice);
        analysis.issues.addAll(0, carriedIssues);
        Counts totals = carried.plus(analysis.counts());
        String nextCheckpoint = end < ordered.size() ? key(ordered.get(end - 1)) : null;

        if (!analysis.blocked) {
            for (Map.Entry<String, Resolved> entry : analysis.resolved.entrySet()) {
                if (!prior.containsKey(entry.getKey()) && entry.getValue().pathHash() != null) {
                    mappings.save(new LegacyProjectMapping(batch.getId(), entry.getKey(),
                            entry.getValue().pathHash(), entry.getValue().projectId()));
                }
            }
            mappings.flush();
            Long owner = Long.parseLong(request.favoritesOwnerId());
            for (JsonNode record : slice) {
                String kind = text(record.get("kind"));
                if ("PROJECT".equals(kind)) {
                    continue;
                }
                Resolved resolved = analysis.resolved.get(text(record.get("sourceProjectId")));
                if (resolved == null) {
                    continue;
                }
                if ("FAVORITE".equals(kind)) {
                    // A legacy favorite becomes a real favorite for the designated owner, not archive filler.
                    if (!favorites.existsByUserIdAndProjectId(owner, resolved.projectId())) {
                        favorites.save(new UserFavorite(owner, resolved.projectId()));
                    }
                    continue;
                }
                records.save(new LegacyRecord(batch.getId(), resolved.projectId(),
                        text(record.get("sourceRecordId")), kind, record.toString()));
            }
            records.flush();
            favorites.flush();
        }

        String status = analysis.blocked ? "FAILED"
                : nextCheckpoint != null || totals.rejected() > 0 ? "PARTIAL" : "SUCCEEDED";
        batch.updateOutcome(status, summary(requestHash, totals, analysis.issues, nextCheckpoint));
        batch = imports.saveAndFlush(batch);
        audit.record(actorId, null, "LEGACY_IMPORT", "IMPORT", batch.getId().toString(), status,
                "projects=" + totals.projects() + "; scripts=" + totals.scripts()
                        + "; rejected=" + totals.rejected(), traceId);
        return new Result(batch.getId().toString(), request.sourceDigest(), status, totals, analysis.issues,
                nextCheckpoint, batch.getCreatedAt());
    }

    /**
     * Resolves every candidate record. A null candidate list means the whole package, which is what a dry
     * run always uses; an empty list genuinely means "nothing left to process".
     */
    private Analysis analyze(JsonNode allRecords, ImportRequest request, Map<String, Resolved> prior,
                             List<JsonNode> candidates) {
        Analysis analysis = new Analysis(prior);
        Map<String, Long> rootMappings = new LinkedHashMap<>();
        Set<String> seenRoots = new LinkedHashSet<>();
        for (RootMapping mapping : request.rootMappings()) {
            if (!seenRoots.add(mapping.sourceRoot())) {
                analysis.error(null, "DUPLICATE_ROOT_MAPPING", "A source root is mapped more than once.");
                continue;
            }
            Long rootId = parseId(mapping.rootId());
            roots.findById(rootId).filter(root -> root.isEnabled()).ifPresentOrElse(
                    root -> rootMappings.put(mapping.sourceRoot(), rootId),
                    () -> analysis.error(null, "ROOT_NOT_FOUND",
                            "The mapped root is missing or disabled; roots are registered separately."));
        }
        boolean ownerUsable = users.findById(parseId(request.favoritesOwnerId()))
                .filter(user -> user.isEnabled()).isPresent();
        if (!ownerUsable) {
            analysis.error(null, "FAVORITES_OWNER_NOT_FOUND", "favoritesOwnerId must be an enabled user.");
        }
        List<JsonNode> candidatesToCheck = candidates != null ? candidates : orderedRecords(allRecords);
        Set<String> seenRecordIds = new LinkedHashSet<>();
        for (JsonNode record : candidatesToCheck) {
            String kind = text(record.get("kind"));
            String recordId = text(record.get("sourceRecordId"));
            if (kind == null || recordId == null || !KIND_ORDER.containsKey(kind)) {
                analysis.error(recordId, "INVALID_RECORD", "Each record needs a known kind and a source id.");
                continue;
            }
            if (!seenRecordIds.add(kind + ":" + recordId)) {
                analysis.error(recordId, "DUPLICATE_SOURCE_ID", "The same source record appears twice.");
                continue;
            }
            switch (kind) {
                case "PROJECT" -> projectRecord(analysis, record, recordId, rootMappings);
                case "SCRIPT" -> dependent(analysis, record, recordId, () -> analysis.scripts++);
                case "DEPLOYMENT" -> deploymentRecord(analysis, record, recordId);
                case "FAVORITE" -> dependent(analysis, record, recordId, () -> {
                    if (ownerUsable) {
                        analysis.favorites++;
                    }
                });
                default -> analysis.error(recordId, "UNKNOWN_KIND", "Unsupported legacy record kind.");
            }
        }
        return analysis;
    }

    private void projectRecord(Analysis analysis, JsonNode record, String recordId, Map<String, Long> rootMappings) {
        String relativePath = text(record.get("relativePath"));
        String sourceProjectId = text(record.get("sourceProjectId"));
        String sourceRoot = text(record.get("sourceRoot"));
        if (relativePath == null || sourceProjectId == null) {
            analysis.error(recordId, "INVALID_RECORD", "A project record needs a source id and relative path.");
            return;
        }
        Long rootId = sourceRoot == null ? null : rootMappings.get(sourceRoot);
        if (rootId == null) {
            analysis.error(recordId, "MISSING_ROOT_MAPPING",
                    "No registered root is mapped for this project's source root.");
            return;
        }
        String pathHash = RootPathPolicy.sha256(relativePath);
        var project = projects.findByRootIdAndPathHash(rootId, pathHash);
        if (project.isEmpty()) {
            analysis.error(recordId, "PROJECT_NOT_FOUND",
                    "The project does not exist under the mapped root; missing data is never invented.");
            return;
        }
        analysis.resolved.put(sourceProjectId, new Resolved(project.get().getId(), pathHash));
        analysis.projects++;
    }

    private void deploymentRecord(Analysis analysis, JsonNode record, String recordId) {
        String environment = text(record.get("environment"));
        if (environment != null) {
            String normalized = environment.trim().toLowerCase(Locale.ROOT);
            if (!ENVIRONMENTS.containsKey(normalized) && !ABBREVIATED_ENVIRONMENTS.containsKey(normalized)) {
                analysis.error(recordId, "AMBIGUOUS_ENVIRONMENT",
                        "The environment needs manual confirmation before it can be mapped.");
                return;
            }
            if (ABBREVIATED_ENVIRONMENTS.containsKey(normalized)) {
                analysis.warn(recordId, "ABBREVIATED_ENVIRONMENT",
                        "A display abbreviation was mapped to " + ABBREVIATED_ENVIRONMENTS.get(normalized) + ".");
            }
        }
        if (record.get("pid") != null && !record.get("pid").isNull()) {
            analysis.warn(recordId, "PID_REQUIRES_VERIFICATION",
                    "A legacy PID is archived as unverified and must be re-checked before any process action.");
        }
        dependent(analysis, record, recordId, () -> analysis.legacyRecords++);
    }

    private void dependent(Analysis analysis, JsonNode record, String recordId, Runnable accepted) {
        String sourceProjectId = text(record.get("sourceProjectId"));
        if (sourceProjectId == null || !analysis.resolved.containsKey(sourceProjectId)) {
            analysis.error(recordId, "UNRESOLVED_PROJECT",
                    "The record references a project that is not mapped in this import.");
            return;
        }
        accepted.run();
    }

    private LegacyPackageStore.LegacyPackage requireMatchingPackage(ImportRequest request) {
        LegacyPackageStore.LegacyPackage staged = packages.load(request.packageId());
        if (!staged.sourceDigest().equals(request.sourceDigest())) {
            throw new DomainException(409, "DIGEST_MISMATCH",
                    "The staged package digest does not match the supplied sourceDigest.");
        }
        if (staged.records().size() > properties.maxRecordsPerImport()) {
            throw new DomainException(413, "PACKAGE_TOO_LARGE", "The package exceeds the configured record limit.");
        }
        return staged;
    }

    private static List<JsonNode> orderedRecords(JsonNode records) {
        List<JsonNode> ordered = new ArrayList<>();
        records.forEach(ordered::add);
        ordered.sort(Comparator.comparingInt((JsonNode node) -> KIND_ORDER.getOrDefault(text(node.get("kind")), 9))
                .thenComparing(node -> String.valueOf(text(node.get("sourceRecordId")))));
        return ordered;
    }

    private static int startIndex(List<JsonNode> ordered, String checkpoint) {
        if (checkpoint == null) {
            return 0;
        }
        for (int index = 0; index < ordered.size(); index++) {
            if (key(ordered.get(index)).compareTo(checkpoint) > 0) {
                return index;
            }
        }
        return ordered.size();
    }

    private static String key(JsonNode record) {
        return String.format("%d:%s", KIND_ORDER.getOrDefault(text(record.get("kind")), 9),
                text(record.get("sourceRecordId")));
    }

    private static String requestHash(ImportRequest request, String idempotencyKey, long actorId) {
        StringBuilder canonical = new StringBuilder(request.packageId()).append('|').append(request.sourceDigest())
                .append('|').append(request.favoritesOwnerId()).append('|').append(request.batchSize())
                .append('|').append(idempotencyKey).append('|').append(actorId);
        request.rootMappings().stream().sorted(Comparator.comparing(RootMapping::sourceRoot))
                .forEach(mapping -> canonical.append('|').append(mapping.sourceRoot()).append('=')
                        .append(mapping.rootId()));
        return RootPathPolicy.sha256(canonical.toString());
    }

    private String summary(String requestHash, Counts counts, List<Issue> issues, String checkpoint) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("requestHash", requestHash);
        summary.put("counts", counts.projects());
        summary.put("scripts", counts.scripts());
        summary.put("favorites", counts.favorites());
        summary.put("legacyRecords", counts.legacyRecords());
        summary.put("rejected", counts.rejected());
        summary.put("checkpoint", checkpoint == null ? "" : checkpoint);
        summary.put("issues", issues.stream().map(issue -> Map.of(
                "recordId", issue.recordId() == null ? "" : issue.recordId(),
                "code", issue.code(), "message", issue.message(), "severity", issue.severity())).toList());
        return json.writeValueAsString(summary);
    }

    private StoredSummary readSummary(LegacyImport batch) {
        JsonNode summary = json.readTree(batch.getSummary());
        Counts counts = new Counts(summary.path("counts").asInt(), summary.path("scripts").asInt(),
                summary.path("favorites").asInt(), summary.path("legacyRecords").asInt(),
                summary.path("rejected").asInt());
        List<Issue> issues = new ArrayList<>();
        for (JsonNode issue : summary.path("issues")) {
            issues.add(new Issue(text(issue.get("recordId")), text(issue.get("code")), text(issue.get("message")),
                    text(issue.get("severity"))));
        }
        String checkpoint = text(summary.get("checkpoint"));
        return new StoredSummary(text(summary.get("requestHash")), counts, issues,
                checkpoint == null || checkpoint.isEmpty() ? null : checkpoint);
    }

    /** The API carries the digest with its algorithm prefix; the column stores bare lowercase hex. */
    private static String hexOf(String digest) {
        return digest.startsWith("sha256:") ? digest.substring("sha256:".length()) : digest;
    }

    private static Long parseId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new DomainException(400, "INVALID_REQUEST", "Identifiers must be decimal strings.");
        }
        return Long.parseLong(value);
    }

    private static String text(JsonNode node) {
        return LegacyPackageStore.text(node);
    }

    private static final class Analysis {
        private final Map<String, Resolved> resolved;
        private final List<Issue> issues = new ArrayList<>();
        private final List<String> favoriteSourceIds = new ArrayList<>();
        private boolean blocked;
        private int projects;
        private int scripts;
        private int favorites;
        private int legacyRecords;
        private int rejected;

        private Analysis(Map<String, Resolved> prior) {
            this.resolved = new LinkedHashMap<>(prior);
        }

        private void error(String recordId, String code, String message) {
            issues.add(new Issue(recordId, code, message, "ERROR"));
            blocked = true;
            rejected++;
        }

        private void warn(String recordId, String code, String message) {
            issues.add(new Issue(recordId, code, message, "WARNING"));
        }

        private Counts counts() {
            return new Counts(projects, scripts, favorites, legacyRecords, rejected);
        }
    }

    private record Resolved(long projectId, String pathHash) {
    }

    public record RootMapping(@NotBlank @Size(max = 1024) String sourceRoot, @NotBlank String rootId) {
    }

    public record ImportRequest(@NotBlank @Size(max = 128) @Pattern(regexp = "^[A-Za-z0-9_-]+$") String packageId,
                                @NotBlank @Pattern(regexp = DIGEST_PATTERN) String sourceDigest,
                                @NotNull @Size(min = 1, max = 100) List<RootMapping> rootMappings,
                                @NotBlank String favoritesOwnerId, @Min(1) @Max(1000) int batchSize,
                                @Size(max = 256) String resumeAfter) {
    }

    public record Issue(String recordId, String code, String message, String severity) {
    }

    public record Counts(int projects, int scripts, int favorites, int legacyRecords, int rejected) {
        static Counts empty() {
            return new Counts(0, 0, 0, 0, 0);
        }

        Counts plus(Counts other) {
            return new Counts(projects + other.projects, scripts + other.scripts, favorites + other.favorites,
                    legacyRecords + other.legacyRecords, rejected + other.rejected);
        }
    }

    public record Preview(String sourceDigest, boolean valid, Counts counts, List<Issue> issues) {
    }

    public record Result(String id, String sourceDigest, String status, Counts counts, List<Issue> issues,
                         String nextCheckpoint, Instant createdAt) {
    }

    private record StoredSummary(String requestHash, Counts counts, List<Issue> issues, String checkpoint) {
        Result asResult(LegacyImport batch) {
            return new Result(batch.getId().toString(), "sha256:" + batch.getSourceDigest(), batch.getStatus(),
                    counts, issues, checkpoint, batch.getCreatedAt());
        }
    }
}
