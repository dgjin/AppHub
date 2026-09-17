package dev.apphub.core.execution;

import dev.apphub.core.error.DomainException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The confirmed P6-07 budget: one job's output is capped. The budget boundary keeps every byte below the
 * cap, the boundary+1 byte is replaced by a single truncation marker, and later output is discarded - a
 * reader must never mistake a cut stream for a complete one.
 */
class JobLogStoreTest {
    private static final String MARKER = "[apphub] output truncated at the configured size budget; "
            + "further output was discarded\n";

    @TempDir
    Path directory;

    @Test
    void anAppendWithinTheBudgetLandsUntouched() throws IOException {
        JobLogStore store = new JobLogStore(directory.toString(), 64);

        store.append(7, "hello");
        store.append(7, " world");

        Path file = directory.resolve("7.log");
        assertThat(Files.readString(file)).isEqualTo("hello world");
        JobLogStore.Chunk chunk = store.read(7, 0, 64);
        assertThat(new String(chunk.bytes(), StandardCharsets.UTF_8)).isEqualTo("hello world");
        assertThat(chunk.endOfFile()).isTrue();
    }

    @Test
    void anAppendCrossingTheBudgetIsCutAtTheLimitAndMarkedExactlyOnce() throws IOException {
        JobLogStore store = new JobLogStore(directory.toString(), 64);
        store.append(3, "a".repeat(40));

        store.append(3, "b".repeat(40));

        Path file = directory.resolve("3.log");
        String content = Files.readString(file);
        // The crossing append keeps the bytes that fit and replaces the rest with the marker.
        assertThat(content).isEqualTo("a".repeat(40) + "b".repeat(24) + "\n" + MARKER);
        assertThat(Files.size(file)).isEqualTo(64L + markerBytes());
        long afterTruncation = Files.size(file);
        store.append(3, "c".repeat(10));
        assertThat(Files.size(file)).isEqualTo(afterTruncation);
        assertThat(Files.readString(file)).isEqualTo(content);
    }

    @Test
    void anExactFillCarriesNoMarkerAndTheNextByteOnlyAddsTheMarker() throws IOException {
        JobLogStore store = new JobLogStore(directory.toString(), 32);
        store.append(9, "x".repeat(32));

        Path file = directory.resolve("9.log");
        // Nothing was discarded yet, so the complete stream must not claim truncation.
        assertThat(Files.readString(file)).isEqualTo("x".repeat(32));

        store.append(9, "y");
        assertThat(Files.readString(file)).isEqualTo("x".repeat(32) + "\n" + MARKER);
        long size = Files.size(file);
        store.append(9, "z");
        assertThat(Files.size(file)).isEqualTo(size);
    }

    @Test
    void theConfirmedBudgetCapsOneJobAtFiftyMebibytes() throws IOException {
        JobLogStore store = new JobLogStore(directory.toString());
        byte[] chunk = new byte[1024 * 1024];
        Arrays.fill(chunk, (byte) 'x');
        String megabyte = new String(chunk, StandardCharsets.US_ASCII);
        for (int index = 0; index < 50; index++) {
            store.append(11, megabyte);
        }

        Path file = directory.resolve("11.log");
        assertThat(Files.size(file)).isEqualTo(50L * 1024 * 1024);

        // Boundary+1: one byte past the confirmed 50 MiB budget is discarded, the marker explains it.
        store.append(11, "one-byte-too-many");
        assertThat(Files.size(file)).isEqualTo(50L * 1024 * 1024 + markerBytes());
        JobLogStore.Chunk tail = store.read(11, 50L * 1024 * 1024 - 4, 4 + (int) markerBytes());
        assertThat(new String(tail.bytes(), StandardCharsets.UTF_8)).isEqualTo("xxxx\n" + MARKER);
    }

    @Test
    void aNonPositiveBudgetFallsBackToTheDefaultNeverToUnlimited() throws IOException {
        assertThat(JobLogStore.DEFAULT_MAX_BYTES).isEqualTo(52_428_800L);

        JobLogStore zero = new JobLogStore(directory.toString(), 0);
        JobLogStore negative = new JobLogStore(directory.toString(), -5);

        zero.append(5, "still bounded");
        negative.append(6, "still bounded");
        assertThat(Files.readString(directory.resolve("5.log"))).isEqualTo("still bounded");
        assertThat(Files.readString(directory.resolve("6.log"))).isEqualTo("still bounded");
    }

    @Test
    void anUnconfiguredStoreRefusesEveryWrite() {
        for (String unconfigured : new String[]{null, "", "   "}) {
            assertThatThrownBy(() -> new JobLogStore(unconfigured).append(1, "output"))
                    .isInstanceOfSatisfying(DomainException.class, refusal -> {
                        assertThat(refusal.getStatus()).isEqualTo(503);
                        assertThat(refusal.getCode()).isEqualTo("LOG_STORE_UNAVAILABLE");
                    });
        }
    }

    private static long markerBytes() {
        return ("\n" + MARKER).getBytes(StandardCharsets.UTF_8).length;
    }
}
