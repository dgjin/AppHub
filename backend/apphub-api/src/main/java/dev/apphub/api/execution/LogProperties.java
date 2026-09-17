package dev.apphub.api.execution;

import dev.apphub.core.error.DomainException;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Base64;

/**
 * Job log storage and cursor signing. Both default to empty, which keeps every log read failing closed rather
 * than serving unredacted output from an unconfigured or unverifiable location.
 */
@ConfigurationProperties(prefix = "apphub.logs")
public record LogProperties(String directory, String cursorKey, Integer cursorTtlSeconds) {

    public LogProperties {
        directory = directory == null ? "" : directory.trim();
        cursorKey = cursorKey == null ? "" : cursorKey.trim();
        cursorTtlSeconds = cursorTtlSeconds == null || cursorTtlSeconds < 1 ? 900 : cursorTtlSeconds;
    }

    /** Resolved on use so an unconfigured deployment still boots and fails closed per request. */
    public byte[] cursorKeyBytes() {
        if (cursorKey.isBlank()) {
            throw new DomainException(503, "LOG_STORE_UNAVAILABLE", "No log cursor key is configured.");
        }
        byte[] material;
        try {
            material = Base64.getDecoder().decode(cursorKey);
        } catch (IllegalArgumentException malformed) {
            throw new DomainException(503, "LOG_STORE_UNAVAILABLE", "The log cursor key is not valid base64.");
        }
        if (material.length != 32) {
            throw new DomainException(503, "LOG_STORE_UNAVAILABLE", "The log cursor key must be 32 bytes.");
        }
        return material;
    }
}
