package dev.apphub.core.secret;

import dev.apphub.core.error.DomainException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The secret store must fail closed when unconfigured and never persist or leak plaintext. */
class SecretStoreTest {
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final char[] VALUE = "plaintext-marker-9a7f".toCharArray();

    @TempDir
    Path directory;

    @Test
    void unconfiguredStoreRefusesEveryOperation() {
        SecretStore unconfigured = new SecretStore("", "");
        assertThatThrownBy(() -> unconfigured.store(1, 1, 1, VALUE))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("No secret store directory");
        SecretStore keyless = new SecretStore(directory.toString(), "");
        assertThatThrownBy(() -> keyless.store(1, 1, 1, VALUE))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("No master key");
        SecretStore shortKey = new SecretStore(directory.toString(),
                Base64.getEncoder().encodeToString(new byte[16]));
        assertThatThrownBy(() -> shortKey.store(1, 1, 1, VALUE))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    void storedBytesNeverContainThePlaintextAndRoundTripExactly() throws IOException {
        SecretStore store = new SecretStore(directory.toString(), MASTER_KEY);
        SecretStore.Stored stored = store.store(7, 9, 3, VALUE);

        assertThat(stored.ciphertextDigest()).matches("[a-f0-9]{64}");
        Path file = directory.resolve(stored.storageKey());
        assertThat(file).exists();
        byte[] onDisk = Files.readAllBytes(file);
        assertThat(new String(onDisk, java.nio.charset.StandardCharsets.ISO_8859_1))
                .doesNotContain("plaintext-marker");
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path candidate : files.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(candidate),
                        java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("plaintext-marker");
            }
        }
        assertThat(store.load(stored.storageKey(), 7, 9, 3)).isEqualTo(VALUE);
    }

    @Test
    void aTamperedBodyOrADifferentVersionContextFailsClosed() throws IOException {
        SecretStore store = new SecretStore(directory.toString(), MASTER_KEY);
        SecretStore.Stored stored = store.store(1, 2, 1, VALUE);
        Path file = directory.resolve(stored.storageKey());

        // The same ciphertext under a different version identity must not decrypt.
        assertThatThrownBy(() -> store.load(stored.storageKey(), 1, 2, 2))
                .isInstanceOf(DomainException.class);
        byte[] tampered = Files.readAllBytes(file);
        tampered[tampered.length - 1] ^= 0x01;
        Files.write(file, tampered);
        assertThatThrownBy(() -> store.load(stored.storageKey(), 1, 2, 1))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("cannot be decrypted");
    }

    @Test
    void aStorageKeyCannotEscapeTheConfiguredDirectory() {
        SecretStore store = new SecretStore(directory.toString(), MASTER_KEY);
        assertThatThrownBy(() -> store.load("../../etc/passwd", 1, 1, 1))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("left the secret store");
    }
}
