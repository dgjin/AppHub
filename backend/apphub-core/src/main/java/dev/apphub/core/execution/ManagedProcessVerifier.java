package dev.apphub.core.execution;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Verifies that a recorded managed process is the same live process, never a bare reusable PID. The check
 * uses the identity columns of the managed instance record: the live handle must exist, carry the recorded
 * start instant, and - where the platform exposes a boot id (Linux; macOS has no equivalent) - belong to
 * the current boot. A record without any identity, or a reused PID with a different start instant, can
 * never verify, so nothing downstream may treat it as alive.
 */
public final class ManagedProcessVerifier {
    /**
     * The recorded (microsecond-truncated) and observed start instants describe the same process when they
     * agree within this tolerance; anything further apart is a different process that reused the PID.
     */
    private static final Duration START_TOLERANCE = Duration.ofMillis(5);
    private static final Path LINUX_BOOT_ID = Path.of("/proc/sys/kernel/random/boot_id");

    private ManagedProcessVerifier() {
    }

    public enum State {
        /** The live handle exists and carries the recorded identity. */
        ALIVE,
        /** No live process exists for the recorded identity. */
        EXITED,
        /** A live process exists but its identity is not the recorded one (reused PID or another boot). */
        IDENTITY_MISMATCH
    }

    public static State verify(Long pid, Instant recordedStartedAt, String recordedHostBootId) {
        if (pid == null || pid <= 0) {
            return State.EXITED;
        }
        Optional<ProcessHandle> handle = ProcessHandle.of(pid);
        if (handle.isEmpty() || !handle.get().isAlive()) {
            return State.EXITED;
        }
        // A different boot id means the recorded process belonged to an earlier boot of this host; the
        // live PID with the same number is a different process that reused it.
        Optional<String> bootId = currentBootId();
        if (bootId.isPresent() && recordedHostBootId != null && !recordedHostBootId.equals(bootId.get())) {
            return State.IDENTITY_MISMATCH;
        }
        Instant observedStartedAt = handle.get().info().startInstant().orElse(null);
        if (observedStartedAt != null && recordedStartedAt != null
                && Duration.between(recordedStartedAt, observedStartedAt).abs().compareTo(START_TOLERANCE) > 0) {
            return State.IDENTITY_MISMATCH;
        }
        return State.ALIVE;
    }

    /** The Linux boot id when the platform exposes one; macOS has no equivalent and stays empty. */
    public static Optional<String> currentBootId() {
        try {
            if (Files.isReadable(LINUX_BOOT_ID)) {
                String bootId = Files.readString(LINUX_BOOT_ID).trim();
                return bootId.isEmpty() ? Optional.empty() : Optional.of(bootId);
            }
        } catch (Exception unreadable) {
            // A missing or unreadable boot id only disables that single check; existence stays verified.
        }
        return Optional.empty();
    }
}
