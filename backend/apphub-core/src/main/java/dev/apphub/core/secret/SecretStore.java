package dev.apphub.core.secret;

import dev.apphub.core.error.DomainException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Encrypts secret bodies with AES-GCM and stores the ciphertext in a controlled directory, so the database
 * only ever holds a storage key, a ciphertext digest and a master-key identifier. Nothing here logs, echoes
 * or returns plaintext; the plaintext exists only in the caller's byte array and the caller's response.
 */
public final class SecretStore {
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String KEY_REF = "master:v1";

    private final String configuredDirectory;
    private final String configuredMasterKey;
    private final SecureRandom random = new SecureRandom();

    /**
     * Configuration is validated on first use rather than at startup, so an unconfigured deployment still
     * boots and every secret operation fails closed with 503 instead of inventing a key.
     */
    public SecretStore(String configuredDirectory, String configuredMasterKey) {
        this.configuredDirectory = configuredDirectory;
        this.configuredMasterKey = configuredMasterKey;
    }

    public String keyRef() {
        return KEY_REF;
    }

    private Path directory() {
        if (configuredDirectory == null || configuredDirectory.isBlank()) {
            throw unavailable("No secret store directory is configured");
        }
        return Path.of(configuredDirectory).toAbsolutePath().normalize();
    }

    private SecretKeySpec key() {
        if (configuredMasterKey == null || configuredMasterKey.isBlank()) {
            throw unavailable("No master key is configured");
        }
        byte[] material;
        try {
            material = Base64.getDecoder().decode(configuredMasterKey.trim());
        } catch (IllegalArgumentException malformed) {
            throw unavailable("The master key is not valid base64");
        }
        if (material.length != 32) {
            throw unavailable("The master key must be 32 bytes");
        }
        return new SecretKeySpec(material, "AES");
    }

    private static DomainException unavailable(String detail) {
        return new DomainException(503, "SECRET_STORE_UNAVAILABLE", detail + ".");
    }

    /** Encrypts and atomically writes one immutable version, returning its storage key and digest. */
    public Stored store(long projectId, long secretId, long versionNo, char[] plaintext) {
        // Report the storage location problem before the key problem so a misconfiguration is unambiguous.
        directory();
        byte[] body = new String(plaintext).getBytes(StandardCharsets.UTF_8);
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        byte[] ciphertext;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(projectId, secretId, versionNo));
            ciphertext = cipher.doFinal(body);
        } catch (GeneralSecurityException failure) {
            throw new DomainException(503, "SECRET_STORE_UNAVAILABLE", "The secret could not be encrypted.");
        } finally {
            java.util.Arrays.fill(body, (byte) 0);
        }
        byte[] stored = ByteBuffer.allocate(iv.length + ciphertext.length).put(iv).put(ciphertext).array();
        String storageKey = projectId + "/" + secretId + "/" + versionNo + ".enc";
        Path target = resolve(storageKey);
        try {
            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(), ".apphub-secret-", ".tmp");
            Files.write(temporary, stored, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            throw new DomainException(503, "SECRET_STORE_UNAVAILABLE", "The secret could not be stored.");
        } finally {
            java.util.Arrays.fill(stored, (byte) 0);
        }
        return new Stored(storageKey, sha256Hex(stored));
    }

    /** Decrypts exactly the requested stored version; a wrong key or a tampered body fails closed. */
    public char[] load(String storageKey, long projectId, long secretId, long versionNo) {
        Path target = resolve(storageKey);
        byte[] stored;
        try {
            stored = Files.readAllBytes(target);
        } catch (IOException missing) {
            throw new DomainException(503, "SECRET_STORE_UNAVAILABLE", "The stored secret version is unavailable.");
        }
        if (stored.length <= IV_BYTES) {
            throw new DomainException(503, "SECRET_STORE_UNAVAILABLE", "The stored secret version is unusable.");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, stored, 0, IV_BYTES));
            cipher.updateAAD(aad(projectId, secretId, versionNo));
            byte[] plaintext = cipher.doFinal(stored, IV_BYTES, stored.length - IV_BYTES);
            char[] value = new String(plaintext, StandardCharsets.UTF_8).toCharArray();
            java.util.Arrays.fill(plaintext, (byte) 0);
            return value;
        } catch (GeneralSecurityException failure) {
            throw new DomainException(503, "SECRET_STORE_UNAVAILABLE", "The stored secret version cannot be decrypted.");
        } finally {
            java.util.Arrays.fill(stored, (byte) 0);
        }
    }

    private Path resolve(String storageKey) {
        Path root = directory();
        Path target = root.resolve(storageKey).normalize();
        if (!target.startsWith(root)) {
            throw new DomainException(503, "SECRET_STORE_UNAVAILABLE", "The storage key left the secret store.");
        }
        return target;
    }

    private static byte[] aad(long projectId, long secretId, long versionNo) {
        return (projectId + ":" + secretId + ":" + versionNo).getBytes(StandardCharsets.UTF_8);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    public record Stored(String storageKey, String ciphertextDigest) {
    }
}
