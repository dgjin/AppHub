package dev.apphub.core.project;

import dev.apphub.core.error.DomainException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Canonicalizes a requested root directory and confines it to operator-approved bases.
 *
 * <p>The client never supplies the stored path: only the resolved real path is persisted, symlinks are
 * followed before the containment check, and an empty base list denies every registration so a
 * misconfigured deployment cannot widen the readable surface.
 */
public final class RootPathPolicy {
    public static final int MAX_PATH_LENGTH = 4096;

    private RootPathPolicy() {
    }

    public static RegisteredRoot canonicalize(String requested, List<String> allowedBases) {
        if (requested == null || requested.isBlank() || requested.length() > MAX_PATH_LENGTH
                || requested.indexOf('\0') >= 0) {
            throw invalid();
        }
        Path candidate;
        try {
            Path raw = Path.of(requested);
            if (!raw.isAbsolute()) {
                throw invalid();
            }
            candidate = raw.toRealPath();
        } catch (InvalidPathException | IOException failure) {
            throw invalid();
        }
        if (!Files.isDirectory(candidate)) {
            throw invalid();
        }
        if (!isWithinApprovedBase(candidate, allowedBases)) {
            throw new DomainException(403, "ROOT_NOT_APPROVED",
                    "The directory is not inside an approved root base.");
        }
        String canonicalPath = candidate.toString();
        if (canonicalPath.length() > MAX_PATH_LENGTH) {
            throw invalid();
        }
        return new RegisteredRoot(canonicalPath, sha256(canonicalPath));
    }

    private static boolean isWithinApprovedBase(Path candidate, List<String> allowedBases) {
        if (allowedBases == null || allowedBases.isEmpty()) {
            return false;
        }
        for (String base : allowedBases) {
            if (base == null || base.isBlank()) {
                continue;
            }
            try {
                Path rawBase = Path.of(base);
                if (!rawBase.isAbsolute()) {
                    continue;
                }
                Path realBase = rawBase.toRealPath();
                if (candidate.startsWith(realBase)) {
                    return true;
                }
            } catch (InvalidPathException | IOException ignored) {
                // An unusable base never grants access.
            }
        }
        return false;
    }

    /** Rejects a new root that duplicates or overlaps an existing one in either direction. */
    public static void requireNoOverlap(String canonicalPath, List<String> existingCanonicalPaths) {
        for (String existing : existingCanonicalPaths) {
            if (existing == null) {
                continue;
            }
            if (existing.equals(canonicalPath) || canonicalPath.startsWith(existing + "/")
                    || existing.startsWith(canonicalPath + "/")) {
                throw new DomainException(409, "ROOT_OVERLAP",
                        "The directory duplicates or overlaps a registered root.");
            }
        }
    }

    public static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static DomainException invalid() {
        return new DomainException(400, "INVALID_REQUEST", "path must be an existing absolute directory.");
    }

    public record RegisteredRoot(String canonicalPath, String pathHash) {
    }
}
