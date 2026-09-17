package dev.apphub.api.execution;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAccess;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.config.ConfigVersion;
import dev.apphub.core.config.ConfigVersionRepository;
import dev.apphub.core.config.ConfigVersionSecretRefRepository;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.ExecutionJob;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.RootPathPolicy;
import dev.apphub.core.script.ProjectScript;
import dev.apphub.core.script.ProjectScriptRepository;
import dev.apphub.core.script.ScriptVersion;
import dev.apphub.core.script.ScriptVersionRepository;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Submits a task for one approved script version. The client names a script and parameters only: the argv is
 * built here from the stored template, each parameter becomes exactly one argv element, and no shell string,
 * command text, working directory, environment or timeout can be supplied by the caller.
 */
@Service
public class JobSubmissionService {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_.-]*)}");

    private final ExecutionJobRepository jobs;
    private final ProjectRepository projects;
    private final ProjectScriptRepository scripts;
    private final ScriptVersionRepository scriptVersions;
    private final ConfigVersionRepository configVersions;
    private final ConfigVersionSecretRefRepository secretRefs;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;
    private final ObjectMapper json;

    public JobSubmissionService(ExecutionJobRepository jobs, ProjectRepository projects,
                                ProjectScriptRepository scripts, ScriptVersionRepository scriptVersions,
                                ConfigVersionRepository configVersions, ConfigVersionSecretRefRepository secretRefs,
                                ProjectAuthorizationService authorization, ActorService actors, AuditService audit,
                                ObjectMapper json) {
        this.jobs = jobs;
        this.projects = projects;
        this.scripts = scripts;
        this.scriptVersions = scriptVersions;
        this.configVersions = configVersions;
        this.secretRefs = secretRefs;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TaskAccepted submit(long projectId, long scriptId, String expectedKind, ExecuteRequest body,
                               String idempotencyKey, String traceId) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "Idempotency-Key must be 1 to 128 characters of A-Z, a-z, 0-9, dot, underscore, colon or dash.");
        }
        Long actorId = actors.currentUserId();
        ProjectAccess access = authorization.require(actorId, projectId, ProjectAction.RUN);
        ProjectScript script = scripts.findById(parseId(body.scriptId()))
                .filter(candidate -> candidate.getProjectId().equals(projectId))
                .orElseThrow(() -> new DomainException(404, "SCRIPT_NOT_FOUND", "The script was not found."));
        if (script.isArchived() || !script.isEnabled()) {
            throw new DomainException(409, "SCRIPT_UNAVAILABLE",
                    "The script is disabled or archived and cannot be executed.");
        }
        ScriptVersion version = resolveVersion(projectId, script, body.scriptVersionId());
        // The kind belongs to the immutable version, so it is checked after the version is pinned.
        if (!expectedKind.equals(version.getKind())) {
            throw new DomainException(409, "SCRIPT_KIND_MISMATCH",
                    "This endpoint only accepts " + expectedKind + " script versions.");
        }
        if (!"GENERAL".equals(version.getSensitiveCategory())) {
            throw new DomainException(409, "SCRIPT_CATEGORY_GUARDED",
                    "Deploy and cleanup definitions must use their dedicated guarded flows.");
        }
        Long configVersionId = resolveConfig(projectId, body.configVersionId(), access);
        Map<String, Object> parameters = validateParameters(version, body.parameters());
        ArrayNode argv = bindArgv(version, parameters);
        String payload = payload(script, version, configVersionId, parameters, argv);
        String requestHash = RootPathPolicy.sha256(payload + "|" + idempotencyKey + "|" + actorId);

        Optional<ExecutionJob> existing = jobs.findByRequestedByAndIdempotencyScopeAndTypeAndIdempotencyKey(
                actorId, "project:" + projectId, expectedKind, idempotencyKey);
        if (existing.isPresent()) {
            ExecutionJob replay = existing.get();
            if (!replay.getRequestHash().equals(requestHash)) {
                throw new DomainException(409, "IDEMPOTENCY_KEY_REUSED",
                        "The idempotency key was already used for a different request.");
            }
            return new TaskAccepted(replay.getId().toString(), replay.getStatus());
        }
        Project project = projects.findById(projectId).orElseThrow();
        ExecutionJob job = jobs.saveAndFlush(ExecutionJob.projectJob(projectId, project.getRootId(), script.getId(),
                version.getId(), configVersionId, expectedKind, payload, actorId, idempotencyKey, requestHash,
                traceId));
        audit.record(actorId, projectId, expectedKind.equals("COMMAND") ? "COMMAND_QUEUE" : "SERVICE_QUEUE",
                "SCRIPT", script.getId().toString(), "SUCCESS",
                "Queued script version " + version.getVersionNo() + " with " + parameters.size() + " parameter(s).",
                traceId);
        return new TaskAccepted(job.getId().toString(), job.getStatus());
    }

    /** The version is supplied or resolved to the current head, and always pinned on the job row. */
    private ScriptVersion resolveVersion(long projectId, ProjectScript script, String requestedVersionId) {
        if (requestedVersionId == null || requestedVersionId.isBlank()) {
            if (script.getCurrentVersionId() == null) {
                throw new DomainException(409, "SCRIPT_WITHOUT_VERSION", "The script has no approved version.");
            }
            return scriptVersions.findByProjectIdAndScriptIdAndId(projectId, script.getId(),
                    script.getCurrentVersionId()).orElseThrow();
        }
        return scriptVersions.findByProjectIdAndScriptIdAndId(projectId, script.getId(), parseId(requestedVersionId))
                .orElseThrow(() -> new DomainException(404, "SCRIPT_VERSION_NOT_FOUND",
                        "The supplied version does not belong to this script."));
    }

    /** A pinned configuration must belong to the project, and referencing secrets needs SECRET_USE. */
    private Long resolveConfig(long projectId, String configVersionId, ProjectAccess access) {
        if (configVersionId == null || configVersionId.isBlank()) {
            return null;
        }
        long id = parseId(configVersionId);
        ConfigVersion version = configVersions.findById(id)
                .filter(candidate -> candidate.getProjectId().equals(projectId))
                .orElseThrow(() -> new DomainException(404, "CONFIG_VERSION_NOT_FOUND",
                        "The configuration version does not belong to this project."));
        List<?> references = secretRefs.findByProjectIdAndConfigVersionId(projectId, version.getId());
        if (!references.isEmpty() && !access.allows(ProjectAction.USE_SECRET)) {
            throw new DomainException(403, "FORBIDDEN",
                    "The pinned configuration references secrets, which requires SECRET_USE.");
        }
        return version.getId();
    }

    private Map<String, Object> validateParameters(ScriptVersion version, Map<String, Object> provided) {
        JsonNode schema = json.readTree(version.getParameterSchema());
        JsonNode properties = schema.path("properties");
        Map<String, Object> values = provided == null ? Map.of() : provided;
        for (String name : values.keySet()) {
            if (properties.get(name) == null) {
                throw new DomainException(400, "INVALID_PARAMETERS",
                        "Unknown parameter for this version: " + name);
            }
        }
        Map<String, Object> bound = new LinkedHashMap<>();
        for (String name : properties.propertyNames()) {
            JsonNode definition = properties.get(name);
            Object value = values.get(name);
            if (value == null) {
                if (schema.path("required").toString().contains("\"" + name + "\"")) {
                    throw new DomainException(400, "INVALID_PARAMETERS", "Missing required parameter: " + name);
                }
                continue;
            }
            bound.put(name, requireTyped(name, definition, value));
        }
        return bound;
    }

    private Object requireTyped(String name, JsonNode definition, Object value) {
        String type = definition.path("type").asText();
        Object typed = switch (type) {
            case "string" -> {
                if (!(value instanceof String text)) {
                    throw new DomainException(400, "INVALID_PARAMETERS", name + " must be a string.");
                }
                int maxLength = definition.path("maxLength").asInt(4096);
                if (text.length() > maxLength) {
                    throw new DomainException(400, "INVALID_PARAMETERS", name + " exceeds its maximum length.");
                }
                yield text;
            }
            case "integer" -> {
                if (!(value instanceof Number number) || number.longValue() != number.doubleValue()) {
                    throw new DomainException(400, "INVALID_PARAMETERS", name + " must be an integer.");
                }
                yield number.longValue();
            }
            case "number" -> {
                if (!(value instanceof Number number)) {
                    throw new DomainException(400, "INVALID_PARAMETERS", name + " must be a number.");
                }
                yield number.doubleValue();
            }
            case "boolean" -> {
                if (!(value instanceof Boolean flag)) {
                    throw new DomainException(400, "INVALID_PARAMETERS", name + " must be a boolean.");
                }
                yield flag;
            }
            default -> throw new DomainException(400, "INVALID_PARAMETERS", "Unsupported parameter type: " + type);
        };
        JsonNode bounds = definition.get("enum");
        if (bounds != null && bounds.isArray()) {
            boolean allowed = false;
            for (JsonNode option : bounds) {
                allowed = allowed || option.asText().equals(String.valueOf(typed));
            }
            if (!allowed) {
                throw new DomainException(400, "INVALID_PARAMETERS", name + " is outside its allowed values.");
            }
        }
        return typed;
    }

    /**
     * Binds the stored template: each placeholder is replaced by one parameter value inside a single argv
     * element, so a value containing spaces or shell metacharacters can never become a second argument or a
     * shell command. {null} marks an omitted optional parameter.
     */
    private ArrayNode bindArgv(ScriptVersion version, Map<String, Object> parameters) {
        JsonNode template = json.readTree(version.getArgsTemplate());
        ArrayNode argv = json.createArrayNode();
        for (JsonNode element : template) {
            String raw = element.asText();
            var matcher = PLACEHOLDER.matcher(raw);
            StringBuilder boundElement = new StringBuilder();
            int cursor = 0;
            boolean omitted = false;
            while (matcher.find()) {
                String name = matcher.group(1);
                if (!parameters.containsKey(name)) {
                    omitted = true;
                    break;
                }
                boundElement.append(raw, cursor, matcher.start()).append(String.valueOf(parameters.get(name)));
                cursor = matcher.end();
            }
            if (omitted) {
                continue;
            }
            boundElement.append(raw.substring(cursor));
            argv.add(boundElement.toString());
        }
        return argv;
    }

    private String payload(ProjectScript script, ScriptVersion version, Long configVersionId,
                           Map<String, Object> parameters, ArrayNode argv) {
        ObjectNode payload = json.createObjectNode();
        payload.put("scriptId", script.getId().toString());
        payload.put("scriptVersionId", version.getId().toString());
        payload.put("versionNo", version.getVersionNo());
        payload.put("executable", version.getExecutable());
        payload.put("cwdRelativePath", version.getCwdRelativePath());
        payload.put("timeoutSeconds", version.getTimeoutSeconds());
        payload.set("argv", argv);
        payload.set("parameters", json.valueToTree(parameters));
        if (configVersionId != null) {
            payload.put("configVersionId", configVersionId.toString());
        }
        return payload.toString();
    }

    private static long parseId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new DomainException(400, "INVALID_REQUEST", "Identifiers must be decimal strings.");
        }
        return Long.parseLong(value);
    }

    public record ExecuteRequest(@NotBlank String scriptId, String scriptVersionId, String configVersionId,
                                 @NotNull Map<String, Object> parameters) {
    }

    public record TaskAccepted(String jobId, String status) {
    }
}
