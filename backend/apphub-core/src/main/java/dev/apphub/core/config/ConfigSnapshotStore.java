package dev.apphub.core.config;

import dev.apphub.core.error.DomainException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Stores immutable configuration snapshots (non-secret fields plus secret version references) outside the
 * database, so the schema only holds a storage key and a digest. The snapshot never contains a secret value.
 * Configuration is validated on first use so an unconfigured deployment boots and fails closed.
 */
public final class ConfigSnapshotStore {
    private final String configuredDirectory;

    public ConfigSnapshotStore(String configuredDirectory) {
        this.configuredDirectory = configuredDirectory;
    }

    public String store(long projectId, long configId, long versionNo, String snapshotJson) {
        Path root = directory();
        String storageKey = projectId + "/" + configId + "/" + versionNo + ".json";
        Path target = root.resolve(storageKey).normalize();
        if (!target.startsWith(root)) {
            throw unavailable("The storage key left the configuration store");
        }
        try {
            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(), ".apphub-config-", ".tmp");
            Files.writeString(temporary, snapshotJson, StandardCharsets.UTF_8);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            throw unavailable("The configuration snapshot could not be stored");
        }
        return storageKey;
    }

    public String load(String storageKey) {
        Path root = directory();
        Path target = root.resolve(storageKey).normalize();
        if (!target.startsWith(root)) {
            throw unavailable("The storage key left the configuration store");
        }
        try {
            return Files.readString(target, StandardCharsets.UTF_8);
        } catch (IOException missing) {
            throw new DomainException(503, "CONFIG_STORE_UNAVAILABLE",
                    "The configuration snapshot is unavailable.");
        }
    }

    public static String digestOf(String snapshotJson) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(snapshotJson.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private Path directory() {
        if (configuredDirectory == null || configuredDirectory.isBlank()) {
            throw unavailable("No configuration snapshot directory is configured");
        }
        return Path.of(configuredDirectory).toAbsolutePath().normalize();
    }

    private static DomainException unavailable(String detail) {
        return new DomainException(503, "CONFIG_STORE_UNAVAILABLE", detail + ".");
    }
}
