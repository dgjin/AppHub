package dev.apphub.core.execution;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static dev.apphub.core.execution.ManagedProcessStopper.Outcome.ALREADY_EXITED;
import static dev.apphub.core.execution.ManagedProcessStopper.Outcome.IDENTITY_MISMATCH;
import static dev.apphub.core.execution.ManagedProcessStopper.Outcome.IDENTITY_MISSING;
import static dev.apphub.core.execution.ManagedProcessStopper.Outcome.STOPPED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Stopping against real processes: only a verified identity authorises a signal, the whole captured
 * tree must be observed gone, and anything that cannot be confirmed stays unconfirmed instead of being
 * reported stopped. The recorded identity is always what the live handle reports, exactly as the
 * launcher will record it.
 */
class ManagedProcessStopperTest {

    @Test
    void aVerifiedTreeReceivesTerminateAndIsConfirmedStopped() throws Exception {
        Process root = new ProcessBuilder("/bin/sh", "-c", "/bin/sleep 300 & wait $!").start();
        List<ProcessHandle> descendants = List.of();
        try {
            descendants = awaitDescendants(root, Duration.ofSeconds(5));
            assertThat(descendants).isNotEmpty();
            Instant recorded = root.info().startInstant().orElse(null);
            assumeTrue(recorded != null, "the platform does not expose a start instant");

            long started = System.nanoTime();
            var result = ManagedProcessStopper.stop(root.pid(), recorded, bootId());
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

            assertThat(result.outcome()).isEqualTo(STOPPED);
            assertThat(result.confirmed()).isTrue();
            assertThat(result.errorCode()).isNull();
            assertThat(root.isAlive()).isFalse();
            assertThat(descendants).allMatch(handle -> !handle.isAlive());
            // The tree exited during the TERM grace: the stop never had to escalate to KILL.
            assertThat(elapsed).isLessThan(ManagedProcessStopper.TERMINATE_GRACE);
        } finally {
            kill(root, descendants);
        }
    }

    @Test
    void aReusedPidWithADifferentStartInstantIsNeverSignalled() throws Exception {
        Process child = new ProcessBuilder("/bin/sleep", "300").start();
        try {
            Instant recorded = child.info().startInstant().orElse(null);
            assumeTrue(recorded != null, "the platform does not expose a start instant");

            var result = ManagedProcessStopper.stop(child.pid(), recorded.minusSeconds(3600), bootId());

            // The recorded process is confirmed gone (its PID was reused), and the stranger was not touched.
            assertThat(result.outcome()).isEqualTo(IDENTITY_MISMATCH);
            assertThat(result.confirmed()).isTrue();
            assertThat(result.errorCode()).isNull();
            assertThat(child.isAlive()).isTrue();
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
    }

    @Test
    void anAlreadyGoneProcessIsAConfirmedStop() throws Exception {
        Process done = new ProcessBuilder("/bin/sh", "-c", "exit 0").start();
        long pid = done.pid();
        done.waitFor();

        var result = ManagedProcessStopper.stop(pid, Instant.now(), "a-previous-boot");

        assertThat(result.outcome()).isEqualTo(ALREADY_EXITED);
        assertThat(result.confirmed()).isTrue();
        assertThat(result.errorCode()).isNull();
    }

    @Test
    void aRecordWithoutAUsableIdentityIsNeverSignalled() throws Exception {
        Process child = new ProcessBuilder("/bin/sleep", "300").start();
        try {
            assertThat(ManagedProcessStopper.stop(null, Instant.now(), null).outcome())
                    .isEqualTo(IDENTITY_MISSING);
            assertThat(ManagedProcessStopper.stop(0L, Instant.now(), null).outcome())
                    .isEqualTo(IDENTITY_MISSING);
            assertThat(ManagedProcessStopper.stop(-3L, null, null).outcome())
                    .isEqualTo(IDENTITY_MISSING);
            // A PID without the recorded start instant would be a blind kill: it is refused as well.
            var blind = ManagedProcessStopper.stop(child.pid(), null, null);

            assertThat(blind.outcome()).isEqualTo(IDENTITY_MISSING);
            assertThat(blind.confirmed()).isFalse();
            assertThat(blind.errorCode()).isEqualTo(ManagedProcessStopper.ERROR_IDENTITY_MISSING);
            assertThat(child.isAlive()).isTrue();
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
    }

    @Test
    void aDifferentBootIdIsOnlyCheckedWhereThePlatformExposesOne() throws Exception {
        Process child = new ProcessBuilder("/bin/sleep", "300").start();
        try {
            Instant recorded = child.info().startInstant().orElse(null);
            assumeTrue(recorded != null, "the platform does not expose a start instant");

            var result = ManagedProcessStopper.stop(child.pid(), recorded, "a-previous-boot");

            if (ManagedProcessVerifier.currentBootId().isPresent()) {
                // Linux: the live PID belongs to a previous boot, so it is a reused PID and stays untouched.
                assertThat(result.outcome()).isEqualTo(IDENTITY_MISMATCH);
                assertThat(child.isAlive()).isTrue();
            } else {
                // macOS has no boot id: existence and start instant verified, so the stop proceeds.
                assertThat(result.outcome()).isEqualTo(STOPPED);
                assertThat(result.confirmed()).isTrue();
                assertThat(child.isAlive()).isFalse();
            }
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
    }

    @Test
    void aTreeThatIgnoresTerminateIsKilledWithinTheSecondGraceAndConfirmed() throws Exception {
        Path directory = Files.createTempDirectory("stopper-test");
        Path ready = directory.resolve("term-ignored");
        // The shell traps TERM and signals readiness through a file, so the trap is certainly installed
        // before the stop starts (a TERM racing the exec would kill it by default). It keeps a child
        // around: the TERM grace must expire and the KILL phase must finish the tree, still without
        // ever claiming success early.
        Process root = new ProcessBuilder("/bin/sh", "-c",
                "trap '' TERM; touch " + ready + "; while :; do /bin/sleep 1; done").start();
        try {
            assertThat(awaitFile(ready, Duration.ofSeconds(5))).as("trap installation").isTrue();
            Instant recorded = root.info().startInstant().orElse(null);
            assumeTrue(recorded != null, "the platform does not expose a start instant");

            long started = System.nanoTime();
            var result = ManagedProcessStopper.stop(root.pid(), recorded, bootId());
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

            assertThat(result.outcome()).isEqualTo(STOPPED);
            assertThat(result.confirmed()).isTrue();
            assertThat(root.isAlive()).isFalse();
            // The stop waited out the full TERM grace before escalating, and KILL then finished the tree.
            assertThat(elapsed).isGreaterThanOrEqualTo(ManagedProcessStopper.TERMINATE_GRACE);
            assertThat(elapsed).isLessThan(ManagedProcessStopper.TERMINATE_GRACE
                    .plus(ManagedProcessStopper.KILL_GRACE));
        } finally {
            kill(root, List.of());
            Files.deleteIfExists(ready);
            Files.deleteIfExists(directory);
        }
    }

    private static String bootId() {
        return ManagedProcessVerifier.currentBootId().orElse(null);
    }

    private static boolean awaitFile(Path file, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(file)) {
                return true;
            }
            Thread.sleep(20);
        }
        return Files.exists(file);
    }

    private static List<ProcessHandle> awaitDescendants(Process root, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            List<ProcessHandle> descendants = root.descendants().toList();
            if (!descendants.isEmpty()) {
                return descendants;
            }
            Thread.sleep(20);
        }
        return List.of();
    }

    private static void kill(Process root, List<ProcessHandle> descendants) throws Exception {
        descendants.forEach(ProcessHandle::destroyForcibly);
        root.descendants().forEach(ProcessHandle::destroyForcibly);
        root.destroyForcibly();
        root.waitFor();
    }
}
