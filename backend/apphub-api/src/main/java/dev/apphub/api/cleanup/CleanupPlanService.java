package dev.apphub.api.cleanup;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.cleanup.CleanupPlan;
import dev.apphub.core.cleanup.CleanupPlanItem;
import dev.apphub.core.cleanup.CleanupPlanItemRepository;
import dev.apphub.core.cleanup.CleanupPlanRepository;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.ExecutionJob;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.execution.ServiceInstanceRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.ProjectRoot;
import dev.apphub.core.project.ProjectRootRepository;
import dev.apphub.core.project.RootPathPolicy;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Freezes a cleanup inventory for a small allowlist of cache directory names, then consumes it exactly once.
 * The plan is a measurement snapshot, never a standing deletion permission: confirmation only enqueues, and
 * every deletion check happens again when the work is claimed and per item.
 */
@Service
public class CleanupPlanService {
    /** Only these cache directory names can ever be targeted; a caller never supplies a path. */
    private static final Set<String> CACHE_TARGETS = Set.of("node_modules", ".next", "dist", "build", "target",
            "__pycache__", ".venv", "venv", ".cache", ".turbo", "coverage", ".pytest_cache", ".nuxt", ".mypy_cache");
    private static final java.util.regex.Pattern IDEMPOTENCY_KEY =
            java.util.regex.Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private final CleanupPlanRepository plans;
    private final CleanupPlanItemRepository items;
    private final ProjectRepository projects;
    private final ProjectRootRepository roots;
    private final ExecutionJobRepository jobs;
    private final ServiceInstanceRepository instances;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final CleanupProperties properties;

    public CleanupPlanService(CleanupPlanRepository plans, CleanupPlanItemRepository items,
                              ProjectRepository projects, ProjectRootRepository roots, ExecutionJobRepository jobs,
                              ServiceInstanceRepository instances, ProjectAuthorizationService authorization,
                              ActorService actors, AuditService audit, CleanupProperties properties) {
        this.plans = plans;
        this.items = items;
        this.projects = projects;
        this.roots = roots;
        this.jobs = jobs;
        this.instances = instances;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.properties = properties;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PlanView create(long projectId, CreatePlanRequest body, String traceId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.CLEANUP);
        List<String> targets = validateTargets(body.targets());
        Project project = requireProject(projectId);
        requireNothingInUse(projectId);
        Path projectDirectory = projectDirectory(project);

        List<MeasuredItem> measured = new ArrayList<>();
        for (String target : targets) {
            measured.addAll(measure(projectDirectory, target, projectId));
        }
        measured.sort(Comparator.comparing(MeasuredItem::target)
                .thenComparing(item -> item.relativePath() == null ? "" : item.relativePath()));
        Instant createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant expiresAt = createdAt.plusSeconds(properties.planTtlSeconds());
        String version = versionToken(measured, projectId, expiresAt);
        Long estimatedBytes = measured.stream().anyMatch(item -> item.estimatedBytes() == null) ? null
                : measured.stream().mapToLong(MeasuredItem::estimatedBytes).sum();

        CleanupPlan plan = plans.saveAndFlush(new CleanupPlan(projectId, actorId, version, project.getVersion(),
                estimatedBytes, expiresAt));
        int itemNo = 0;
        for (MeasuredItem item : measured) {
            items.save(new CleanupPlanItem(projectId, plan.getId(), itemNo++, item.target(), item.relativePath(),
                    item.objectIdentity(), item.stateDigest(), "[]", item.estimatedBytes(), item.errorCode()));
        }
        items.flush();
        audit.record(actorId, projectId, "CLEANUP_PLAN_CREATE", "CLEANUP_PLAN", plan.getId().toString(), "SUCCESS",
                "Froze " + measured.size() + " item(s) for targets " + targets + ".", traceId);
        return view(plan, items.findByProjectIdAndPlanIdOrderByItemNo(projectId, plan.getId()));
    }

    /** Read-only: no rescan, no substitution, and only the creating actor may read their own plan. */
    @Transactional(readOnly = true)
    public PlanView get(long projectId, long planId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.CLEANUP);
        CleanupPlan plan = requireOwnPlan(projectId, planId, actorId);
        return view(plan, items.findByProjectIdAndPlanIdOrderByItemNo(projectId, plan.getId()));
    }

    /** Enqueues the single consumption of a frozen plan; it never stops services and never deletes here. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Confirmation confirm(long projectId, ConfirmRequest body, String idempotencyKey, String traceId) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters of A-Z, a-z, 0-9, dot, underscore, colon or dash.");
        }
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.CLEANUP);
        long planId = parseId(body.planId());
        CleanupPlan plan = requireOwnPlan(projectId, planId, actorId);
        // The API carries the digest with its algorithm prefix; the column stores bare lowercase hex.
        if (!("sha256:" + plan.getVersion()).equals(body.version())) {
            throw new DomainException(409, "PLAN_VERSION_MISMATCH",
                    "The plan version does not match; create a new preview.");
        }
        // A replay is resolved before any consumption check: the job already exists and its own queue state
        // must not turn an idempotent retry into a refusal.
        // The unique key on cleanup_plan_id is what makes consumption single: one plan, at most one job.
        var existing = jobs.findByCleanupPlanId(planId);
        if (existing.isPresent()) {
            ExecutionJob job = existing.get();
            if (!idempotencyKey.equals(job.getIdempotencyKey())) {
                throw new DomainException(409, "PLAN_ALREADY_CONSUMED",
                        "The plan was already consumed by another request.");
            }
            return new Confirmation(job.getId().toString(), job.getStatus());
        }
        if (plan.getExpiresAt().isBefore(Instant.now())) {
            throw new DomainException(409, "PLAN_EXPIRED", "The plan expired; create a new preview.");
        }
        List<CleanupPlanItem> frozen = items.findByProjectIdAndPlanIdOrderByItemNo(projectId, planId);
        frozen.stream().filter(item -> item.getErrorCode() != null).findFirst().ifPresent(item -> {
            throw new DomainException(409, "PLAN_HAS_UNRESOLVED_ERRORS",
                    "The plan contains measurement failures; create a new preview.");
        });
        requireNothingInUse(projectId);
        Project project = requireProject(projectId);
        String payload = "{\"cleanupPlanId\":\"" + planId + "\",\"version\":\"" + plan.getVersion() + "\"}";
        String requestHash = RootPathPolicy.sha256(payload + "|" + idempotencyKey + "|" + actorId);
        ExecutionJob job;
        try {
            job = jobs.saveAndFlush(ExecutionJob.cleanupJob(projectId, project.getRootId(), planId, payload,
                    actorId, idempotencyKey, requestHash, traceId));
        } catch (DataIntegrityViolationException alreadyConsumed) {
            throw new DomainException(409, "PLAN_ALREADY_CONSUMED", "The plan was already consumed.");
        }
        audit.record(actorId, projectId, "CLEANUP_CONFIRM", "CLEANUP_PLAN", Long.toString(planId), "SUCCESS",
                "Queued the single consumption of the frozen plan.", traceId);
        return new Confirmation(job.getId().toString(), job.getStatus());
    }

    private List<String> validateTargets(List<String> requested) {
        if (requested == null || requested.isEmpty() || requested.size() > 100) {
            throw new DomainException(400, "INVALID_REQUEST", "targets must list 1 to 100 cache identifiers.");
        }
        Set<String> distinct = new TreeSet<>();
        for (String target : requested) {
            if (target == null || !CACHE_TARGETS.contains(target)) {
                throw new DomainException(400, "INVALID_REQUEST",
                        "Unknown cache target; only allowlisted identifiers are accepted: " + target);
            }
            distinct.add(target);
        }
        return List.copyOf(distinct);
    }

    /**
     * Walks the bounded tree one directory at a time so an unreadable sibling cannot make every other target
     * unmeasurable. A directory that cannot be listed is reported only when it is the one being measured.
     */
    private List<MeasuredItem> measure(Path projectDirectory, String target, long projectId) {
        List<MeasuredItem> found = new ArrayList<>();
        Deque<Path> pending = new ArrayDeque<>();
        pending.add(projectDirectory);
        int visited = 0;
        while (!pending.isEmpty() && visited < properties.maxItems()) {
            Path directory = pending.poll();
            visited++;
            List<Path> children;
            try (Stream<Path> entries = Files.list(directory)) {
                children = entries.sorted().toList();
            } catch (IOException | UncheckedIOException | SecurityException unreadable) {
                if (directory.getFileName().toString().equals(target)) {
                    found.add(new MeasuredItem(target, projectDirectory.relativize(directory).toString(),
                            null, null, null, "SCAN_FAILED"));
                }
                continue;
            }
            for (Path child : children) {
                if (!Files.isDirectory(child)) {
                    continue;
                }
                if (child.getFileName().toString().equals(target)) {
                    found.add(measureOne(projectDirectory, child, target, projectId));
                    continue;
                }
                if (projectDirectory.relativize(child).getNameCount() < properties.maxScanDepth()) {
                    pending.add(child);
                }
            }
        }
        return found;
    }

    private MeasuredItem measureOne(Path projectDirectory, Path candidate, String target, long projectId) {
        String relativePath = projectDirectory.relativize(candidate).toString();
        try {
            if (Files.isSymbolicLink(candidate)) {
                return new MeasuredItem(target, relativePath, null, null, null, "SYMLINK_REFUSED");
            }
            long[] total = {0L};
            StringBuilder fingerprint = new StringBuilder();
            try (Stream<Path> entries = Files.walk(candidate)) {
                for (Path entry : entries.filter(Files::isRegularFile).toList()) {
                    if (Files.isSymbolicLink(entry)) {
                        return new MeasuredItem(target, relativePath, null, null, null, "SYMLINK_REFUSED");
                    }
                    long size = Files.size(entry);
                    total[0] += size;
                    fingerprint.append(candidate.relativize(entry)).append(':').append(size)
                            .append(':').append(Files.getLastModifiedTime(entry).toMillis()).append('\n');
                }
            }
            String identity = "v1:" + projectId + ":" + relativePath;
            return new MeasuredItem(target, relativePath, identity, RootPathPolicy.sha256(fingerprint.toString()),
                    total[0], null);
        } catch (IOException | UncheckedIOException | SecurityException unmeasurable) {
            // A failed measurement is recorded as a failure, never as a zero-byte item.
            return new MeasuredItem(target, relativePath, null, null, null, "MEASUREMENT_FAILED");
        }
    }

    private void requireNothingInUse(long projectId) {
        if (jobs.countActiveForProject(projectId) > 0) {
            throw new DomainException(409, "PROJECT_BUSY",
                    "Active jobs must finish before cleanup can be planned or consumed.");
        }
        if (instances.countNotStopped(projectId) > 0) {
            throw new DomainException(409, "PROJECT_BUSY",
                    "Managed services must be stopped before cleanup can be planned or consumed.");
        }
    }

    private CleanupPlan requireOwnPlan(long projectId, long planId, long actorId) {
        CleanupPlan plan = plans.findByIdAndProjectId(planId, projectId)
                .orElseThrow(() -> new DomainException(404, "PLAN_NOT_FOUND", "The plan was not found."));
        if (!plan.getCreatedBy().equals(actorId)) {
            // ADMIN does not bypass the creator-bound confirmation either.
            throw new DomainException(404, "PLAN_NOT_FOUND", "The plan was not found.");
        }
        return plan;
    }

    private Project requireProject(long projectId) {
        return projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
    }

    private Path projectDirectory(Project project) {
        ProjectRoot root = roots.findById(project.getRootId())
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project root was not found."));
        try {
            Path rootReal = Path.of(root.getCanonicalPath()).toRealPath();
            Path projectReal = rootReal.resolve(project.getRelativePath()).toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!projectReal.startsWith(rootReal) || !Files.isDirectory(projectReal)) {
                throw new DomainException(404, "PROJECT_NOT_FOUND", "The project directory is not reachable.");
            }
            return projectReal;
        } catch (IOException | RuntimeException unavailable) {
            throw new DomainException(404, "PROJECT_NOT_FOUND", "The project directory is not reachable.");
        }
    }

    private static String versionToken(List<MeasuredItem> measured, long projectId, Instant expiresAt) {
        StringBuilder canonical = new StringBuilder(projectId + "@" + expiresAt).append('\n');
        measured.forEach(item -> canonical.append(item.target()).append('|').append(item.relativePath()).append('|')
                .append(item.objectIdentity()).append('|').append(item.stateDigest()).append('|')
                .append(item.estimatedBytes()).append('|').append(item.errorCode()).append('\n'));
        return RootPathPolicy.sha256(canonical.toString());
    }

    private PlanView view(CleanupPlan plan, List<CleanupPlanItem> frozen) {
        List<ItemView> items = frozen.stream().map(item -> new ItemView(item.getItemNo(), item.getTarget(),
                item.getRelativePath(), item.getObjectIdentity(),
                item.getStateDigest() == null ? null : "sha256:" + item.getStateDigest(),
                List.of(), item.getEstimatedBytes(), item.getErrorCode())).toList();
        return new PlanView(Long.toString(plan.getId()), plan.getProjectId().toString(),
                "sha256:" + plan.getVersion(), plan.getCreatedBy().toString(), plan.getCreatedAt(),
                plan.getExpiresAt(), items, plan.getEstimatedBytes());
    }

    private static long parseId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new DomainException(400, "INVALID_REQUEST", "Identifiers must be decimal strings.");
        }
        return Long.parseLong(value);
    }

    private record MeasuredItem(String target, String relativePath, String objectIdentity, String stateDigest,
                                Long estimatedBytes, String errorCode) {
    }

    public record CreatePlanRequest(@NotEmpty @Size(max = 100) List<@Size(max = 64) String> targets) {
    }

    public record ConfirmRequest(String planId, String version) {
    }

    public record ItemView(int itemNo, String target, String relativePath, String objectIdentity,
                           String stateDigest, List<String> referencedVersions, Long estimatedBytes,
                           String errorCode) {
    }

    public record PlanView(String planId, String projectId, String version, String createdBy, Instant createdAt,
                           Instant expiresAt, List<ItemView> items, Long estimatedBytes) {
    }

    public record Confirmation(String jobId, String status) {
    }

}
