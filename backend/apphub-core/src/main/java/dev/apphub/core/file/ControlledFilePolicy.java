package dev.apphub.core.file;

import dev.apphub.core.error.DomainException;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The ordinary-file boundary. Secrets are refused unconditionally here, before any filesystem call and
 * regardless of who is asking, so no administrator flag, reveal parameter or write path can bypass it.
 *
 * <p>The classification is deliberately fail-closed: a path or a body that merely looks like it could carry
 * a secret is refused rather than served.
 */
public final class ControlledFilePolicy {
    public static final int MAX_BYTES = 1_048_576;

    private static final Pattern RELATIVE_PATH =
            Pattern.compile("^(?!/)(?![A-Za-z]:)(?!.*(?:^|/)\\.\\.(?:/|$))[^\\\\\\u0000]+$");
    private static final List<String> FORBIDDEN_SEGMENTS = List.of(
            ".env", ".git", ".ssh", ".aws", ".gnupg", ".apphub", ".secrets", ".vault",
            "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "credentials", "secrets", "secret", "keystore",
            ".npmrc", ".netrc", ".git-credentials", ".htpasswd", ".pgpass", ".my.cnf");
    private static final List<String> FORBIDDEN_SUFFIXES = List.of(
            ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".truststore");
    private static final List<String> FORBIDDEN_FRAGMENTS = List.of(
            "private-key", "private_key", "secret-key", "secret_key", "service-account", "service_account");
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?im)^\\s*[A-Za-z0-9_.-]*(password|passwd|secret|token|api[_-]?key|credential|passphrase)"
                    + "[A-Za-z0-9_.-]*\\s*[:=]\\s*\\S+");
    private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----");

    private ControlledFilePolicy() {
    }

    /** Validates syntax, then refuses every secret alias before the caller touches the filesystem. */
    public static String requireOrdinaryRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank() || relativePath.length() > 1024
                || !RELATIVE_PATH.matcher(relativePath).matches()) {
            throw new DomainException(400, "INVALID_PATH",
                    "relativePath must be a canonical root-relative POSIX path without traversal.");
        }
        for (String segment : relativePath.split("/")) {
            String lower = segment.toLowerCase(Locale.ROOT);
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if (lower.equals(".env") || lower.startsWith(".env.")) {
                throw secret();
            }
            if (FORBIDDEN_SEGMENTS.contains(lower)) {
                throw secret();
            }
            for (String suffix : FORBIDDEN_SUFFIXES) {
                if (lower.endsWith(suffix)) {
                    throw secret();
                }
            }
            for (String fragment : FORBIDDEN_FRAGMENTS) {
                if (lower.contains(fragment)) {
                    throw secret();
                }
            }
            if (lower.startsWith("id_rsa") || lower.startsWith("id_ed25519") || lower.startsWith("id_ecdsa")) {
                throw secret();
            }
        }
        return relativePath;
    }

    /** A body must be small, well-formed UTF-8 and cannot look like it carries a secret. */
    public static byte[] requireClassifiableContent(String content) {
        if (content == null) {
            throw new DomainException(400, "INVALID_REQUEST", "content is required.");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            throw new DomainException(413, "CONTENT_TOO_LARGE",
                    "Ordinary file content is limited to " + MAX_BYTES + " UTF-8 bytes.");
        }
        if (content.indexOf('\0') >= 0) {
            throw new DomainException(403, "SECRET_PATH_FORBIDDEN",
                    "Binary or NUL-containing content cannot be classified as an ordinary file.");
        }
        if (PEM_PRIVATE_KEY.matcher(content).find() || SECRET_ASSIGNMENT.matcher(content).find()) {
            throw new DomainException(403, "SECRET_PATH_FORBIDDEN",
                    "The content cannot be safely classified as ordinary non-secret text.");
        }
        return bytes;
    }

    /** Rejects bytes that are not valid UTF-8, and any content the writer would refuse. */
    public static String requireReadableContent(byte[] bytes) {
        if (bytes.length > MAX_BYTES) {
            throw new DomainException(413, "CONTENT_TOO_LARGE",
                    "Ordinary file content is limited to " + MAX_BYTES + " UTF-8 bytes.");
        }
        String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException notText) {
            throw new DomainException(403, "SECRET_PATH_FORBIDDEN",
                    "The file is not valid UTF-8 text and cannot be classified as an ordinary file.");
        }
        requireClassifiableContent(decoded);
        return decoded;
    }

    public static String etagFor(byte[] bytes) {
        return "\"" + sha256Hex(bytes) + "\"";
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static DomainException secret() {
        return new DomainException(403, "SECRET_PATH_FORBIDDEN",
                "Ordinary file access never covers secret paths, key stores or internal state.");
    }
}
