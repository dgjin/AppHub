package dev.apphub.core.release;

import dev.apphub.core.error.DomainException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The artifact store is append-only and fails closed: stored bytes define the digest, keys are never overwritten. */
class ArtifactStoreTest {
    @TempDir
    Path directory;

    @Test
    void theStoredBytesAreDigestedAndLiveUnderTheVersionKey() throws IOException {
        Path built = Files.writeString(Files.createTempFile("built-", ".bin"), "artifact-bytes-1f4a");
        ArtifactStore store = new ArtifactStore(directory.toString());

        ArtifactStore.Stored stored = store.store(7, 9, "v1.0.0", 42, built);

        assertThat(stored.storageKey()).isEqualTo("7/9/v1.0.0/42.bin");
        Path onDisk = directory.resolve(stored.storageKey());
        // The recorded digest describes exactly the stored bytes, so a later start reads back what was verified.
        assertThat(stored.digest()).isEqualTo(sha256(onDisk));
        assertThat(Files.readString(onDisk)).isEqualTo("artifact-bytes-1f4a");
        // Only the published file remains; the temporary scratch file never survives a publish.
        try (var files = Files.list(directory.resolve("7/9/v1.0.0"))) {
            assertThat(files.map(path -> path.getFileName().toString())).containsExactly("42.bin");
        }
    }

    @Test
    void anOccupiedVersionKeyIsRefusedAndTheStoredBytesStayUntouched() throws IOException {
        Path first = Files.writeString(Files.createTempFile("first-", ".bin"), "first-bytes");
        Path second = Files.writeString(Files.createTempFile("second-", ".bin"), "second-bytes");
        ArtifactStore store = new ArtifactStore(directory.toString());
        store.store(1, 2, "v1", 3, first);

        assertThatThrownBy(() -> store.store(1, 2, "v1", 3, second))
                .isInstanceOfSatisfying(DomainException.class, refusal -> {
                    assertThat(refusal.getStatus()).isEqualTo(409);
                    assertThat(refusal.getCode()).isEqualTo("ARTIFACT_EXISTS");
                });
        assertThat(Files.readString(directory.resolve("1/2/v1/3.bin"))).isEqualTo("first-bytes");
    }

    @Test
    void anUnconfiguredStoreRefusesEveryWrite() throws IOException {
        Path built = Files.writeString(Files.createTempFile("built-", ".bin"), "artifact");
        for (String unconfigured : new String[]{null, "", "   "}) {
            assertThatThrownBy(() -> new ArtifactStore(unconfigured).store(1, 2, "v1", 3, built))
                    .isInstanceOfSatisfying(DomainException.class, refusal -> {
                        assertThat(refusal.getStatus()).isEqualTo(503);
                        assertThat(refusal.getCode()).isEqualTo("ARTIFACT_STORE_UNAVAILABLE");
                    });
        }
    }

    @Test
    void aVersionLabelThatWouldLeaveTheStoreIsRefused() throws IOException {
        Path built = Files.writeString(Files.createTempFile("built-", ".bin"), "artifact");
        ArtifactStore store = new ArtifactStore(directory.toString());

        assertThatThrownBy(() -> store.store(1, 2, "../../../../tmp", 3, built))
                .isInstanceOfSatisfying(DomainException.class, refusal -> {
                    assertThat(refusal.getStatus()).isEqualTo(503);
                    assertThat(refusal.getCode()).isEqualTo("ARTIFACT_STORE_UNAVAILABLE");
                });
    }

    @Test
    void anUnreadableOrVanishedArtifactIsRefusedAsMissing() throws IOException {
        Path ghost = Files.writeString(Files.createTempFile("ghost-", ".bin"), "artifact");
        Files.delete(ghost);
        ArtifactStore store = new ArtifactStore(directory.toString());

        assertThatThrownBy(() -> store.store(1, 2, "v1", 3, ghost))
                .isInstanceOfSatisfying(DomainException.class, refusal -> {
                    assertThat(refusal.getStatus()).isEqualTo(409);
                    assertThat(refusal.getCode()).isEqualTo("ARTIFACT_MISSING");
                });
        assertThatThrownBy(() -> ArtifactStore.digestOf(directory.resolve("absent.bin")))
                .isInstanceOfSatisfying(DomainException.class, refusal -> {
                    assertThat(refusal.getStatus()).isEqualTo(409);
                    assertThat(refusal.getCode()).isEqualTo("ARTIFACT_MISSING");
                });
    }

    @Test
    void aRetainedArtifactVerifiesAgainstItsRecordedDigest() throws IOException {
        Path built = Files.writeString(Files.createTempFile("built-", ".bin"), "retained-bytes");
        ArtifactStore store = new ArtifactStore(directory.toString());
        ArtifactStore.Stored stored = store.store(4, 6, "v2.0.0", 8, built);

        // The untouched stored artifact is the one a rollback would start from, so verification passes.
        store.verifyRetained(stored.storageKey(), stored.digest());
    }

    @Test
    void aTamperedRetainedArtifactIsRefusedByDigest() throws IOException {
        Path built = Files.writeString(Files.createTempFile("built-", ".bin"), "retained-bytes");
        ArtifactStore store = new ArtifactStore(directory.toString());
        ArtifactStore.Stored stored = store.store(4, 6, "v2.0.0", 8, built);

        Files.writeString(directory.resolve(stored.storageKey()), "replacement-bytes");
        assertThatThrownBy(() -> store.verifyRetained(stored.storageKey(), stored.digest()))
                .isInstanceOfSatisfying(DomainException.class, refusal -> {
                    assertThat(refusal.getStatus()).isEqualTo(409);
                    assertThat(refusal.getCode()).isEqualTo("ARTIFACT_DIGEST_MISMATCH");
                });
    }

    @Test
    void aVanishedOrEscapingRetainedArtifactIsRefusedAsMissing() throws IOException {
        Path built = Files.writeString(Files.createTempFile("built-", ".bin"), "retained-bytes");
        ArtifactStore store = new ArtifactStore(directory.toString());
        ArtifactStore.Stored stored = store.store(4, 6, "v2.0.0", 8, built);
        Files.delete(directory.resolve(stored.storageKey()));

        for (String key : new String[]{stored.storageKey(), "../outside.bin", ""}) {
            assertThatThrownBy(() -> store.verifyRetained(key, stored.digest()))
                    .isInstanceOfSatisfying(DomainException.class, refusal -> {
                        assertThat(refusal.getStatus()).isEqualTo(409);
                        assertThat(refusal.getCode()).isEqualTo("ARTIFACT_MISSING");
                    });
        }
    }

    @Test
    void anUnconfiguredStoreRefusesVerificationToo() {
        for (String unconfigured : new String[]{null, "", "   "}) {
            assertThatThrownBy(() -> new ArtifactStore(unconfigured).verifyRetained("1/2/v1/3.bin", "deadbeef"))
                    .isInstanceOfSatisfying(DomainException.class, refusal -> {
                        assertThat(refusal.getStatus()).isEqualTo(503);
                        assertThat(refusal.getCode()).isEqualTo("ARTIFACT_STORE_UNAVAILABLE");
                    });
        }
    }

    @Test
    void aPublishThatWouldExceedTheQuotaIsRefusedWithoutLandedBytes() throws IOException {
        Path first = Files.writeString(Files.createTempFile("first-", ".bin"), "a".repeat(600));
        Path second = Files.writeString(Files.createTempFile("second-", ".bin"), "b".repeat(600));
        ArtifactStore store = new ArtifactStore(directory.toString(), 1000);
        store.store(1, 2, "v1", 3, first);

        // Boundary+1: the store already holds 600 of its 1000 bytes, so the next 600 cannot fit.
        assertThatThrownBy(() -> store.store(1, 2, "v1", 4, second))
                .isInstanceOfSatisfying(DomainException.class, refusal -> {
                    assertThat(refusal.getStatus()).isEqualTo(409);
                    assertThat(refusal.getCode()).isEqualTo("ARTIFACT_QUOTA_EXCEEDED");
                });
        // The refusal lands before any byte: no partial entry, and the stored artifact is untouched.
        assertThat(Files.exists(directory.resolve("1/2/v1/4.bin"))).isFalse();
        assertThat(Files.readString(directory.resolve("1/2/v1/3.bin"))).isEqualTo("a".repeat(600));
    }

    @Test
    void aPublishThatExactlyFillsTheQuotaIsAcceptedAndOneByteMoreIsRefused() throws IOException {
        Path first = Files.writeString(Files.createTempFile("first-", ".bin"), "a".repeat(600));
        Path second = Files.writeString(Files.createTempFile("second-", ".bin"), "b".repeat(400));
        Path oneMore = Files.writeString(Files.createTempFile("third-", ".bin"), "c");
        ArtifactStore store = new ArtifactStore(directory.toString(), 1000);

        // Boundary: 600 + 400 is exactly the quota, so it is accepted.
        store.store(1, 2, "v1", 3, first);
        store.store(1, 2, "v1", 4, second);

        // Boundary+1: a single further byte no longer fits.
        assertThatThrownBy(() -> store.store(1, 2, "v1", 5, oneMore))
                .isInstanceOfSatisfying(DomainException.class, refusal -> {
                    assertThat(refusal.getStatus()).isEqualTo(409);
                    assertThat(refusal.getCode()).isEqualTo("ARTIFACT_QUOTA_EXCEEDED");
                });
        assertThat(Files.readString(directory.resolve("1/2/v1/4.bin"))).isEqualTo("b".repeat(400));
    }

    @Test
    void aNonPositiveQuotaFallsBackToTheDefaultNeverToUnlimited() throws IOException {
        // The confirmed P6-07 budget is 5 GiB for the whole store.
        assertThat(ArtifactStore.DEFAULT_QUOTA_BYTES).isEqualTo(5_368_709_120L);
        Path built = Files.writeString(Files.createTempFile("built-", ".bin"), "artifact");

        ArtifactStore zero = new ArtifactStore(directory.toString(), 0);
        ArtifactStore negative = new ArtifactStore(directory.toString(), -1);

        assertThat(zero.store(2, 3, "v1", 9, built).storageKey()).isEqualTo("2/3/v1/9.bin");
        assertThat(negative.store(2, 3, "v1", 10, built).storageKey()).isEqualTo("2/3/v1/10.bin");
    }

    @Test
    void anUnmeasurableStoreRefusesToClaimTheQuota() throws IOException {
        Path sealed = Files.createDirectories(directory.resolve("sealed"));
        Files.writeString(sealed.resolve("kept.bin"), "kept");
        Path built = Files.writeString(Files.createTempFile("built-", ".bin"), "artifact");
        Files.setPosixFilePermissions(sealed, PosixFilePermissions.fromString("---------"));
        try {
            boolean unmeasurable;
            try (var walked = Files.walk(directory)) {
                try {
                    walked.forEach(ignored -> { });
                    unmeasurable = false;
                } catch (UncheckedIOException expected) {
                    unmeasurable = true;
                }
            }
            // A privileged account (for example root) still reads a sealed directory; then nothing is proven.
            assumeTrue(unmeasurable, "the platform still allowed walking a sealed directory");

            ArtifactStore store = new ArtifactStore(directory.toString(), 1000);
            assertThatThrownBy(() -> store.store(1, 2, "v1", 3, built))
                    .isInstanceOfSatisfying(DomainException.class, refusal -> {
                        assertThat(refusal.getStatus()).isEqualTo(503);
                        assertThat(refusal.getCode()).isEqualTo("ARTIFACT_STORE_UNAVAILABLE");
                    });
        } finally {
            // The temp-directory cleanup must be able to traverse and delete the sealed directory again.
            Files.setPosixFilePermissions(sealed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }
}
