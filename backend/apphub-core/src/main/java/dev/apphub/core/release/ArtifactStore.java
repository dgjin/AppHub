package dev.apphub.core.release;

import dev.apphub.core.error.DomainException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Stores immutable built artifacts outside the database, so the release row only holds a storage key and
 * the digest of the stored bytes. Nothing is ever overwritten: an existing entry for the same version key
 * is refused, and only the atomic move publishes a fully written file. The store is validated on first
 * use, so an unconfigured deployment fails closed instead of publishing unverifiable releases.
 *
 * <p>The store also holds a total capacity budget ({@link #DEFAULT_QUOTA_BYTES}, the confirmed P6-07
 * budget). A publish that would push the store past the budget is refused before any byte lands, so the
 * artifact tree can only fill up to the quota; the check reads the tree as it is at publish time, which
 * is exact for the single-runner deployment and may transiently overshoot only if several runners store
 * concurrently.
 */
public final class ArtifactStore {
    /** The confirmed P6-07 budget for the whole artifact store: 5 GiB. */
    public static final long DEFAULT_QUOTA_BYTES = 5L * 1024 * 1024 * 1024;
    private final String configuredDirectory;
    private final long quotaBytes;

    public ArtifactStore(String configuredDirectory) {
        this(configuredDirectory, DEFAULT_QUOTA_BYTES);
    }

    /** A non-positive quota is treated as unconfigured and falls back to the budget, never to unlimited. */
    public ArtifactStore(String configuredDirectory, long quotaBytes) {
        this.configuredDirectory = configuredDirectory;
        this.quotaBytes = quotaBytes < 1 ? DEFAULT_QUOTA_BYTES : quotaBytes;
    }

    /**
     * Copies one verified artifact into the store and returns its key with the digest of the stored bytes,
     * so the recorded digest always describes exactly what a later start would read back.
     */
    public Stored store(long projectId, long targetId, String versionLabel, long jobId, Path artifact) {
        Path root = directory();
        String storageKey = storageKey(projectId, targetId, versionLabel, jobId);
        Path target = root.resolve(storageKey).normalize();
        if (!target.startsWith(root)) {
            throw unavailable("The storage key left the artifact store");
        }
        try {
            Files.createDirectories(target.getParent());
            // ATOMIC_MOVE replaces an existing target on POSIX, so an occupied key is refused up front.
            if (Files.exists(target)) {
                throw new DomainException(409, "ARTIFACT_EXISTS",
                        "An artifact is already stored under this version key.");
            }
            long incoming = Files.size(artifact);
            long used;
            try {
                used = usageOf(root);
            } catch (IOException | UncheckedIOException unreadable) {
                // An unmeasurable tree cannot be shown to stay inside the budget: publishing anyway
                // would claim a quota the store cannot prove.
                throw unavailable("The artifact store usage could not be measured");
            }
            if (used + incoming > quotaBytes) {
                throw new DomainException(409, "ARTIFACT_QUOTA_EXCEEDED",
                        "Storing this artifact would exceed the configured artifact store capacity.");
            }
            Path temporary = Files.createTempFile(target.getParent(), ".apphub-artifact-", ".tmp");
            try {
                Files.copy(artifact, temporary, StandardCopyOption.REPLACE_EXISTING);
                String digest = digestOf(temporary);
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                return new Stored(storageKey, digest);
            } finally {
                // A no-op after a successful move; a failure leaves no partially published entry behind.
                Files.deleteIfExists(temporary);
            }
        } catch (NoSuchFileException vanished) {
            throw new DomainException(409, "ARTIFACT_MISSING", "The built artifact is no longer present.");
        } catch (IOException failure) {
            throw unavailable("The artifact could not be stored");
        }
    }

    /**
     * Verifies that a stored artifact is still retained and still describes exactly the recorded digest.
     * The real path is compared so a symlink cannot leave the store, and the bytes are re-hashed so a
     * tampered or replaced file is a refusal, never a silently restorable release.
     */
    public void verifyRetained(String storageKey, String expectedDigest) {
        Path root = directory();
        Path candidate = root.resolve(storageKey).normalize();
        if (!candidate.startsWith(root)) {
            throw missingRetained();
        }
        try {
            // Both sides are compared as real paths so a symlinked storage root (for example /var on
            // macOS) is not mistaken for an escaped artifact, while a file whose real location leaves
            // the store still is refused.
            Path realRoot = root.toRealPath();
            Path real = candidate.toRealPath();
            if (!real.startsWith(realRoot) || !Files.isRegularFile(real) || Files.size(real) == 0) {
                throw missingRetained();
            }
            if (!digestOf(real).equals(expectedDigest)) {
                throw new DomainException(409, "ARTIFACT_DIGEST_MISMATCH",
                        "The retained artifact no longer matches the recorded digest.");
            }
        } catch (IOException missing) {
            throw missingRetained();
        }
    }

    private static DomainException missingRetained() {
        return new DomainException(409, "ARTIFACT_MISSING",
                "The recorded artifact is no longer retained in the store.");
    }

    /** The byte size of every regular file already published under the store root. */
    private static long usageOf(Path root) throws IOException {
        try (var files = Files.walk(root)) {
            // Files.walk streams throw UncheckedIOException past the terminal operation, so the caller
            // treats that exactly like an IO failure instead of letting it escape as a runtime surprise.
            return files.filter(Files::isRegularFile)
                    .mapToLong(path -> {
                        try {
                            return Files.size(path);
                        } catch (IOException unreadable) {
                            throw new UncheckedIOException(unreadable);
                        }
                    })
                    .sum();
        }
    }

    public static String storageKey(long projectId, long targetId, String versionLabel, long jobId) {
        return projectId + "/" + targetId + "/" + versionLabel + "/" + jobId + ".bin";
    }

    /** The bare lowercase hexadecimal SHA-256 of a file; the database stores digests without a prefix. */
    public static String digestOf(Path artifact) {
        try (InputStream input = Files.newInputStream(artifact)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException unreadable) {
            throw new DomainException(409, "ARTIFACT_MISSING", "The built artifact could not be read.");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private Path directory() {
        if (configuredDirectory == null || configuredDirectory.isBlank()) {
            throw unavailable("No artifact directory is configured");
        }
        return Path.of(configuredDirectory).toAbsolutePath().normalize();
    }

    private static DomainException unavailable(String detail) {
        return new DomainException(503, "ARTIFACT_STORE_UNAVAILABLE", detail + ".");
    }

    public record Stored(String storageKey, String digest) {
    }
}
