package dev.apphub.api.legacy;

import dev.apphub.core.error.DomainException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Reads a pre-staged import package by opaque identifier. The identifier is never a client path: it must
 * match a strict pattern and resolve inside the configured directory, so no request can read elsewhere.
 */
@Component
public class LegacyPackageStore {
    private static final int SUPPORTED_FORMAT_VERSION = 1;
    private static final String PACKAGE_ID = "[A-Za-z0-9_-]{1,128}";

    private final ImportProperties properties;
    private final ObjectMapper json;

    public LegacyPackageStore(ImportProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    public LegacyPackage load(String packageId) {
        if (properties.packageDirectory().isEmpty()) {
            throw new DomainException(404, "PACKAGE_NOT_FOUND", "No import package directory is configured.");
        }
        if (packageId == null || !packageId.matches(PACKAGE_ID)) {
            throw new DomainException(400, "INVALID_REQUEST", "packageId must be an opaque identifier.");
        }
        Path directory;
        Path file;
        try {
            directory = Path.of(properties.packageDirectory()).toRealPath();
            file = directory.resolve(packageId + ".json").toRealPath();
        } catch (IOException | RuntimeException unavailable) {
            throw new DomainException(404, "PACKAGE_NOT_FOUND", "The import package was not found.");
        }
        if (!file.startsWith(directory) || !Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
            throw new DomainException(404, "PACKAGE_NOT_FOUND", "The import package was not found.");
        }
        JsonNode root;
        try {
            root = json.readTree(Files.readString(file));
        } catch (IOException | RuntimeException unreadable) {
            throw new DomainException(400, "INVALID_PACKAGE", "The import package could not be parsed.");
        }
        int formatVersion = root.path("formatVersion").asInt(-1);
        if (formatVersion != SUPPORTED_FORMAT_VERSION) {
            throw new DomainException(400, "UNSUPPORTED_PACKAGE_FORMAT",
                    "Only import package format version " + SUPPORTED_FORMAT_VERSION + " is supported.");
        }
        String sourceDigest = text(root.get("sourceDigest"));
        JsonNode records = root.get("records");
        if (sourceDigest == null || records == null || !records.isArray()) {
            throw new DomainException(400, "INVALID_PACKAGE", "The import package is missing its digest or records.");
        }
        return new LegacyPackage(formatVersion, sourceDigest, records);
    }

    static String text(JsonNode node) {
        return node == null || node.isNull() || !node.isString() ? null : node.asText();
    }

    public record LegacyPackage(int formatVersion, String sourceDigest, JsonNode records) {
    }
}
