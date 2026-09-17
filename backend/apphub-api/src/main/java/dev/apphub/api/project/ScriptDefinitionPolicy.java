package dev.apphub.api.project;

import dev.apphub.core.error.DomainException;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates an administrator-approved script definition: a fixed executable plus argv template and a typed
 * parameter allowlist, never an arbitrary shell channel. Secret literals are rejected outright because
 * secrets are referenced through configuration, not embedded in a command line.
 */
final class ScriptDefinitionPolicy {
    static final int MAX_ARGS = 128;
    private static final int MAX_TIMEOUT_SECONDS = 86400;
    private static final Set<String> KINDS = Set.of("COMMAND", "SERVICE");
    private static final Set<String> CATEGORIES = Set.of("GENERAL", "DEPLOY", "CLEANUP");
    private static final Set<String> PARAMETER_TYPES = Set.of("string", "integer", "number", "boolean");
    private static final Pattern EXECUTABLE_FORBIDDEN = Pattern.compile("[\\s\\u0000\\u000A\\u000D;|&$`<>]");
    private static final Pattern INLINE_SECRET =
            Pattern.compile("(?i).*(password|passwd|secret|token|api[_-]?key|credential|private[_-]?key)\\s*[=:].*");
    private static final Pattern ENV_ASSIGNMENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=.*");
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,127}");
    private static final Pattern RELATIVE_PATH =
            Pattern.compile("^(?!/)(?![A-Za-z]:)(?!.*(?:^|/)\\.\\.(?:/|$))[^\\\\\\u0000]+$");

    private ScriptDefinitionPolicy() {
    }

    static Validated validate(String executable, JsonNode argsTemplate, JsonNode parameterSchema,
                              String cwdRelativePath, String kind, String sensitiveCategory, int timeoutSeconds,
                              String sourceFile) {
        String cleanExecutable = requireText(executable, "executable", 1024);
        if (EXECUTABLE_FORBIDDEN.matcher(cleanExecutable).find()) {
            throw invalid("executable must be a single argv[0] token without shell metacharacters.");
        }
        List<String> args = validateArgs(argsTemplate);
        validateParameterSchema(parameterSchema);
        String cleanCwd = relativePath(cwdRelativePath, "cwdRelativePath", true);
        String cleanSource = sourceFile == null || sourceFile.isBlank() ? null
                : relativePath(sourceFile, "sourceFile", false);
        if (!KINDS.contains(kind)) {
            throw invalid("kind must be COMMAND or SERVICE.");
        }
        if (!CATEGORIES.contains(sensitiveCategory)) {
            throw invalid("sensitiveCategory must be GENERAL, DEPLOY or CLEANUP.");
        }
        if (timeoutSeconds < 1 || timeoutSeconds > MAX_TIMEOUT_SECONDS) {
            throw invalid("timeoutSeconds must be between 1 and " + MAX_TIMEOUT_SECONDS + ".");
        }
        String argsJson = argsTemplate.toString();
        String schemaJson = parameterSchema.toString();
        return new Validated(cleanExecutable, argsJson, schemaJson, cleanCwd, kind, sensitiveCategory,
                timeoutSeconds, cleanSource,
                sha256(String.join("\n", cleanExecutable, String.join("\u0000", args), schemaJson, cleanCwd, kind,
                        sensitiveCategory, Integer.toString(timeoutSeconds), cleanSource == null ? "" : cleanSource)));
    }

    private static List<String> validateArgs(JsonNode argsTemplate) {
        if (argsTemplate == null || !argsTemplate.isArray() || argsTemplate.size() > MAX_ARGS) {
            throw invalid("argsTemplate must be an array of at most " + MAX_ARGS + " strings.");
        }
        List<String> args = new ArrayList<>();
        for (JsonNode argument : argsTemplate) {
            if (!argument.isString()) {
                throw invalid("argsTemplate entries must be strings.");
            }
            String value = requireText(argument.asText(), "argsTemplate entry", 4096);
            if (INLINE_SECRET.matcher(value).matches() || ENV_ASSIGNMENT.matcher(value).matches()) {
                throw invalid("argsTemplate must not contain inline secret or environment assignments.");
            }
            args.add(value);
        }
        return args;
    }

    private static void validateParameterSchema(JsonNode schema) {
        if (schema == null || !schema.isObject() || !"object".equals(text(schema.get("type")))) {
            throw invalid("parameterSchema must be a JSON object schema with type=object.");
        }
        JsonNode properties = schema.get("properties");
        if (properties == null || !properties.isObject()) {
            throw invalid("parameterSchema.properties must be an object.");
        }
        if (properties.size() > 64) {
            throw invalid("parameterSchema allows at most 64 parameters.");
        }
        Set<String> declared = new LinkedHashSet<>(properties.propertyNames());
        for (String name : declared) {
            if (!FIELD_NAME.matcher(name).matches()) {
                throw invalid("Parameter names must match [A-Za-z_][A-Za-z0-9_.-]*.");
            }
            JsonNode definition = properties.get(name);
            if (definition == null || !definition.isObject()
                    || !PARAMETER_TYPES.contains(text(definition.get("type")))) {
                throw invalid("Each parameter must declare a scalar type of string, integer, number or boolean.");
            }
        }
        JsonNode required = schema.get("required");
        if (required == null || !required.isArray()) {
            throw invalid("parameterSchema.required must be an array of declared parameter names.");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode name : required) {
            String value = text(name);
            if (value == null || !declared.contains(value) || !seen.add(value)) {
                throw invalid("parameterSchema.required must list declared parameter names without repeats.");
            }
        }
        JsonNode additional = schema.get("additionalProperties");
        if (additional == null || !additional.isBoolean() || additional.asBoolean()) {
            throw invalid("parameterSchema.additionalProperties must be false: the allowlist is closed.");
        }
    }

    private static String text(JsonNode node) {
        return node == null || !node.isString() ? null : node.asText();
    }

    static String relativePath(String value, String field, boolean allowDot) {
        String clean = requireText(value, field, 1024);
        if (allowDot && ".".equals(clean)) {
            return clean;
        }
        if (!RELATIVE_PATH.matcher(clean).matches()) {
            throw invalid(field + " must be a root-relative POSIX path without traversal or backslashes.");
        }
        return clean;
    }

    static String requireText(String value, String field, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength || value.indexOf('\0') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw invalid(field + " must be nonblank, single-line and at most " + maxLength + " characters.");
        }
        return value;
    }

    private static DomainException invalid(String detail) {
        return new DomainException(400, "INVALID_REQUEST", detail);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    record Validated(String executable, String argsTemplate, String parameterSchema, String cwdRelativePath,
                     String kind, String sensitiveCategory, int timeoutSeconds, String sourceFile,
                     String manifestDigest) {
    }
}
