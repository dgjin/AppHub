package dev.apphub.api.project;

import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.Environment;
import dev.apphub.core.execution.ExecutionDriver;
import dev.apphub.core.execution.HealthProbe;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict wire policy for the deployment target registry. Only the declared properties are accepted, so
 * free-form command text such as buildCommand/startCommand can never reach a target, and environment and
 * driver are validated against their closed value spaces before anything touches the database.
 */
final class TargetSettingsPolicy {
    static final int MAX_TARGETS = 3;
    private static final Set<String> REQUEST_KEYS = Set.of("items");
    private static final Set<String> SETTINGS_KEYS = Set.of("id", "environment", "driver", "buildScriptVersionId",
            "startScriptVersionId", "artifactPath", "port", "healthPath", "healthTimeoutSeconds");
    private static final Pattern IDENTIFIER = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern SAFE_PROPERTY = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");

    private TargetSettingsPolicy() {
    }

    static List<Parsed> parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("The request body must be a JSON object.");
        }
        requireOnlyDeclared(body, REQUEST_KEYS);
        JsonNode items = body.get("items");
        if (items == null || items.isNull()) {
            throw invalid("items is required.");
        }
        if (!items.isArray() || items.size() > MAX_TARGETS) {
            throw invalid("items must be an array of at most " + MAX_TARGETS + " targets.");
        }
        List<Parsed> parsed = new ArrayList<>();
        for (JsonNode item : items) {
            parsed.add(parseItem(item));
        }
        return parsed;
    }

    private static Parsed parseItem(JsonNode item) {
        if (item == null || !item.isObject()) {
            throw invalid("Every target must be a JSON object.");
        }
        requireOnlyDeclared(item, SETTINGS_KEYS);
        JsonNode idNode = item.get("id");
        Long id = idNode == null || idNode.isNull() ? null : identifier(idNode, "id");
        Environment environment = environment(required(item, "environment"));
        ExecutionDriver driver = driver(required(item, "driver"));
        long buildScriptVersionId = identifier(required(item, "buildScriptVersionId"), "buildScriptVersionId");
        long startScriptVersionId = identifier(required(item, "startScriptVersionId"), "startScriptVersionId");
        String artifactPath = ScriptDefinitionPolicy.relativePath(
                text(required(item, "artifactPath"), "artifactPath"), "artifactPath", false);
        int port = boundedInt(required(item, "port"), "port", 1, 65535);
        String healthPath = healthPath(required(item, "healthPath"));
        int healthTimeoutSeconds = boundedInt(required(item, "healthTimeoutSeconds"), "healthTimeoutSeconds", 1, 300);
        return new Parsed(id, environment, driver, buildScriptVersionId, startScriptVersionId, artifactPath, port,
                healthPath, healthTimeoutSeconds);
    }

    private static Environment environment(JsonNode node) {
        return Environment.fromApiValue(text(node, "environment")).orElseThrow(() ->
                invalid("environment must be DEVELOPMENT, STAGING or PRODUCTION."));
    }

    /** CONTAINER is a reserved enum value: it is refused explicitly instead of looking supported. */
    private static ExecutionDriver driver(JsonNode node) {
        ExecutionDriver driver = ExecutionDriver.fromApiValue(text(node, "driver")).orElseThrow(() ->
                invalid("driver must be LOCAL_PROCESS or CONTAINER."));
        if (!driver.supported()) {
            throw new DomainException(400, "UNSUPPORTED_DRIVER",
                    "The CONTAINER driver is reserved and is not supported in this release.");
        }
        return driver;
    }

    private static String healthPath(JsonNode node) {
        String value = ScriptDefinitionPolicy.requireText(text(node, "healthPath"), "healthPath", 1024);
        // Registration applies exactly the probe's rule, so a path the probe would refuse can never be registered.
        if (!HealthProbe.isValidHealthPath(value)) {
            throw invalid("healthPath must be a rooted HTTP path that the probe can attempt: no whitespace, control"
                    + " bytes, query, fragment or backslash.");
        }
        return value;
    }

    private static int boundedInt(JsonNode node, String field, int min, int max) {
        if (!node.isIntegralNumber()) {
            throw invalid(field + " must be an integer.");
        }
        long value = node.longValue();
        if (value < min || value > max) {
            throw invalid(field + " must be between " + min + " and " + max + ".");
        }
        return (int) value;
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

    private static JsonNode required(JsonNode object, String field) {
        JsonNode value = object.get(field);
        if (value == null || value.isNull()) {
            throw invalid(field + " is required.");
        }
        return value;
    }

    private static void requireOnlyDeclared(JsonNode object, Set<String> allowed) {
        for (String name : object.propertyNames()) {
            if (!allowed.contains(name)) {
                throw invalid(SAFE_PROPERTY.matcher(name).matches()
                        ? "Unsupported property: " + name + "."
                        : "The request contains an unsupported property.");
            }
        }
    }

    private static DomainException invalid(String detail) {
        return new DomainException(400, "INVALID_REQUEST", detail);
    }

    record Parsed(Long id, Environment environment, ExecutionDriver driver, long buildScriptVersionId,
                  long startScriptVersionId, String artifactPath, int port, String healthPath,
                  int healthTimeoutSeconds) {
    }
}
