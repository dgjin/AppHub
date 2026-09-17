package dev.apphub.core.execution;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static dev.apphub.core.execution.ManagedProcessVerifier.State.ALIVE;
import static dev.apphub.core.execution.ManagedProcessVerifier.State.EXITED;
import static dev.apphub.core.execution.ManagedProcessVerifier.State.IDENTITY_MISMATCH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Identity verification against real processes: existence, the recorded start instant and - where the
 * platform exposes one - the boot id must all agree, so a bare reused PID can never pass as the managed
 * process.
 */
class ManagedProcessVerifierTest {

    @Test
    void aLiveProcessCarryingTheRecordedIdentityVerifies() throws Exception {
        Process child = new ProcessBuilder("/bin/sleep", "30").start();
        try {
            Instant recorded = child.info().startInstant().orElse(null);
            String bootId = ManagedProcessVerifier.currentBootId().orElse(null);

            assertThat(ManagedProcessVerifier.verify(child.pid(), recorded, bootId)).isEqualTo(ALIVE);
            // The record stores microseconds: truncation alone must not look like a different process.
            if (recorded != null) {
                assertThat(ManagedProcessVerifier.verify(child.pid(), recorded.truncatedTo(ChronoUnit.MICROS),
                        bootId)).isEqualTo(ALIVE);
            }
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
    }

    @Test
    void anExitedProcessNeverVerifies() throws Exception {
        Process done = new ProcessBuilder("/bin/sh", "-c", "exit 0").start();
        long pid = done.pid();
        done.waitFor();

        assertThat(ManagedProcessVerifier.verify(pid, Instant.now(), "any-boot")).isEqualTo(EXITED);
    }

    @Test
    void aReusedPidWithADifferentStartInstantIsNeverAlive() throws Exception {
        Process child = new ProcessBuilder("/bin/sleep", "30").start();
        try {
            Instant recorded = child.info().startInstant().orElse(null);
            assumeTrue(recorded != null, "the platform does not expose a start instant");

            assertThat(ManagedProcessVerifier.verify(child.pid(), recorded.minusSeconds(3600), null))
                    .isEqualTo(IDENTITY_MISMATCH);
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
    }

    @Test
    void aRecordWithoutProcessIdentityNeverVerifies() {
        assertThat(ManagedProcessVerifier.verify(null, Instant.now(), "boot")).isEqualTo(EXITED);
        assertThat(ManagedProcessVerifier.verify(0L, Instant.now(), "boot")).isEqualTo(EXITED);
        assertThat(ManagedProcessVerifier.verify(-3L, null, null)).isEqualTo(EXITED);
    }

    @Test
    void aDifferentBootIdIsOnlyCheckedWhereThePlatformExposesOne() throws Exception {
        Process child = new ProcessBuilder("/bin/sleep", "30").start();
        try {
            Instant recorded = child.info().startInstant().orElse(null);
            var state = ManagedProcessVerifier.verify(child.pid(), recorded, "a-previous-boot");

            if (ManagedProcessVerifier.currentBootId().isPresent()) {
                // Linux: the live PID belongs to a different boot, so it is a reused PID, never the record.
                assertThat(state).isEqualTo(IDENTITY_MISMATCH);
            } else {
                // macOS has no boot id: development only verifies existence and start instant.
                assertThat(state).isEqualTo(ALIVE);
            }
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
    }
}
