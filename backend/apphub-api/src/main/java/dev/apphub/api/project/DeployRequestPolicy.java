package dev.apphub.api.project;

import dev.apphub.core.error.DomainException;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict wire policy for a deployment request. Only the declared properties are accepted, so no command
 * text, working directory or driver can travel alongside a deployment, and the version is an artifact
 * label (immutable per target) rather than an optimistic-lock number.
 */
final class DeployRequestPolicy {
    private static final Set<String> REQUEST_KEYS = Set.of("targetId", "version", "configVersionId");
    private static final Pattern IDENTIFIER = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern VERSION_LABEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern SAFE_PROPERTY = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");

    private DeployRequestPolicy() {
    }

    static Parsed parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("The request body must be a JSON object.");
        }
        for (String name : body.propertyNames()) {
            if (!REQUEST_KEYS.contains(name)) {
                throw invalid(SAFE_PROPERTY.matcher(name).matches()
                        ? "Unsupported property: " + name + "."
                        : "The request contains an unsupported property.");
            }
        }
        long targetId = identifier(required(body, "targetId"), "targetId");
        String version = text(required(body, "version"), "version");
        if (!VERSION_LABEL.matcher(version).matches()) {
            throw invalid("version must be an artifact label of 1 to 128 letters, digits, dots, dashes "
                    + "or underscores, starting with a letter or digit.");
        }
        long configVersionId = identifier(required(body, "configVersionId"), "configVersionId");
        return new Parsed(targetId, version, configVersionId);
    }

    private static JsonNode required(JsonNode object, String field) {
        JsonNode value = object.get(field);
        if (value == null || value.isNull()) {
            throw invalid(field + " is required.");
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        if (!node.isString()) {
            throw invalid(field + " must be a string.");
        }
        return node.asText();
    }

    private static long identifier(JsonNode node, String field) {
        String value = text(node, field);
        if (!IDENTIFIER.matcher(value).matches()) {
            throw invalid(field + " must be a positive decimal identifier string.");
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            throw invalid(field + " must be a positive decimal identifier string.");
        }
    }

    private static DomainException invalid(String detail) {
        return new DomainException(400, "INVALID_REQUEST", detail);
    }

    record Parsed(long targetId, String version, long configVersionId) {
    }
}
