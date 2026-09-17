package dev.apphub.api.project;

import dev.apphub.core.error.DomainException;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict wire policy for a rollback request. The body names exactly one verified historical release and
 * nothing else: no artifact path, configuration, script version or command may travel with it, because
 * every one of those is re-read from the release row the releaseId points at.
 */
final class RollbackRequestPolicy {
    private static final Set<String> REQUEST_KEYS = Set.of("releaseId");
    private static final Pattern IDENTIFIER = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern SAFE_PROPERTY = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");

    private RollbackRequestPolicy() {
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
        return new Parsed(identifier(required(body, "releaseId"), "releaseId"));
    }

    private static JsonNode required(JsonNode object, String field) {
        JsonNode value = object.get(field);
        if (value == null || value.isNull()) {
            throw invalid(field + " is required.");
        }
        return value;
    }

    private static long identifier(JsonNode node, String field) {
        if (!node.isString()) {
            throw invalid(field + " must be a decimal identifier string.");
        }
        String value = node.asText();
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

    record Parsed(long releaseId) {
    }
}
