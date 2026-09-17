package dev.apphub.runner.execution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** The process boundary itself: no shell, no inherited environment, bounded runtime. */
class ProcessRunnerTest {
    private final ProcessRunner runner = new ProcessRunner();

    @TempDir
    Path workingDirectory;

    @Test
    void argumentsArePassedAsElementsAndNeverInterpretedByAShell() {
        List<String> output = new ArrayList<>();
        ProcessRunner.Outcome outcome = runner.run(
                List.of("/bin/echo", "a;b", "$HOME", "`id`", "&& rm -rf /"),
                workingDirectory, Map.of("PATH", "/usr/bin:/bin"), Duration.ofSeconds(10), output::add);

        assertThat(outcome.started()).isTrue();
        assertThat(outcome.exitCode()).isZero();
        assertThat(String.join("", output)).isEqualTo("a;b $HOME `id` && rm -rf /\n");
    }

    @Test
    void theChildSeesOnlyTheEnvironmentItWasGiven() {
        List<String> output = new ArrayList<>();
        ProcessRunner.Outcome outcome = runner.run(List.of("/usr/bin/env"), workingDirectory,
                Map.of("PATH", "/usr/bin:/bin", "APPHUB_JOB_ONLY", "sentinel-value"),
                Duration.ofSeconds(10), output::add);

        assertThat(outcome.succeeded()).isTrue();
        // Exactly the two supplied variables, so nothing from the runner's own environment was inherited.
        assertThat(output).hasSize(2);
        assertThat(output).anyMatch(line -> line.startsWith("APPHUB_JOB_ONLY=sentinel-value"));
        assertThat(String.join("", output)).doesNotContain("HOME=", "USER=", "SHELL=");
    }

    @Test
    void aNonZeroExitIsReportedAsSuchAndNotAsSuccess() {
        List<String> output = new ArrayList<>();
        ProcessRunner.Outcome outcome = runner.run(List.of("/usr/bin/false"), workingDirectory,
                Map.of("PATH", "/usr/bin:/bin"), Duration.ofSeconds(10), output::add);

        assertThat(outcome.started()).isTrue();
        assertThat(outcome.timedOut()).isFalse();
        assertThat(outcome.exitCode()).isEqualTo(1);
        assertThat(outcome.succeeded()).isFalse();
    }

    @Test
    void aTimedOutProcessIsKilledAndNeverReportedAsFinished() {
        List<String> output = new ArrayList<>();
        long started = System.nanoTime();
        ProcessRunner.Outcome outcome = runner.run(List.of("/bin/sleep", "5"), workingDirectory,
                Map.of("PATH", "/usr/bin:/bin"), Duration.ofMillis(400), output::add);
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertThat(outcome.started()).isTrue();
        assertThat(outcome.timedOut()).isTrue();
        assertThat(outcome.exitCode()).isNull();
        assertThat(outcome.failureCode()).isEqualTo("TIMED_OUT");
        assertThat(outcome.killConfirmed()).isTrue();
        assertThat(outcome.stoppedForCertain()).isTrue();
        assertThat(outcome.succeeded()).isFalse();
        assertThat(outcome.pid()).isPositive();
        assertThat(outcome.processStartedAt()).isNotNull();
        assertThat(elapsedMillis).isLessThan(4_000);
    }

    @Test
    void aTimedOutParentTakesItsDescendantsWithIt() {
        List<String> output = new ArrayList<>();
        // A shell is used here only to create a real two-level tree; the runner itself never uses one.
        ProcessRunner.Outcome outcome = runner.run(
                List.of("/bin/sh", "-c", "sleep 30 & sleep 30"), workingDirectory,
                Map.of("PATH", "/usr/bin:/bin"), Duration.ofMillis(500), output::add);

        assertThat(outcome.timedOut()).isTrue();
        assertThat(outcome.killConfirmed()).isTrue();
        assertThat(outcome.stoppedForCertain()).isTrue();
        assertThat(outcome.descendantsRemaining()).isZero();
    }

    @Test
    void aCancelledProcessIsStoppedAndReportedAsCancelledRatherThanTimedOut() {
        List<String> output = new ArrayList<>();
        long started = System.nanoTime();
        ProcessRunner.Outcome outcome = runner.run(List.of("/bin/sleep", "30"), workingDirectory,
                Map.of("PATH", "/usr/bin:/bin"), Duration.ofSeconds(30), output::add, () -> true);
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertThat(outcome.cancelled()).isTrue();
        assertThat(outcome.timedOut()).isFalse();
        assertThat(outcome.failureCode()).isEqualTo("CANCELLED");
        assertThat(outcome.stoppedForCertain()).isTrue();
        assertThat(outcome.succeeded()).isFalse();
        assertThat(elapsedMillis).isLessThan(5_000);
    }

    @Test
    void killingOneJobNeverSignalsAnUnrelatedProcess() throws IOException {
        Process unrelated = new ProcessBuilder("/bin/sleep", "10").start();
        try {
            ProcessRunner.Outcome outcome = runner.run(List.of("/bin/sleep", "10"), workingDirectory,
                    Map.of("PATH", "/usr/bin:/bin"), Duration.ofMillis(300), null);
            assertThat(outcome.timedOut()).isTrue();
            assertThat(outcome.stoppedForCertain()).isTrue();
            assertThat(unrelated.isAlive()).isTrue();
        } finally {
            unrelated.destroyForcibly();
        }
    }

    @Test
    void theCapturedIdentityIsTheLiveProcessSoAReusedPidCannotImpersonateIt() {
        AtomicLong reportedPid = new AtomicLong(-1);
        AtomicReference<Instant> liveStartInstant = new AtomicReference<>();
        // The child reports its own PID while it is still alive, so the recorded identity can be checked
        // against a live ProcessHandle instead of trusting a number after the fact.
        ProcessRunner.Outcome outcome = runner.run(List.of("/bin/sh", "-c", "echo $$; sleep 30"), workingDirectory,
                Map.of("PATH", "/usr/bin:/bin"), Duration.ofMillis(600), line -> {
                    String candidate = line.trim();
                    if (!candidate.isEmpty() && candidate.chars().allMatch(Character::isDigit)) {
                        long pid = Long.parseLong(candidate);
                        reportedPid.set(pid);
                        ProcessHandle.of(pid).flatMap(handle -> handle.info().startInstant())
                                .ifPresent(liveStartInstant::set);
                    }
                });

        assertThat(outcome.timedOut()).isTrue();
        assertThat(outcome.stoppedForCertain()).isTrue();
        assertThat(outcome.pid()).isEqualTo(reportedPid.get());
        assertThat(liveStartInstant.get()).isNotNull().isEqualTo(outcome.processStartedAt());
        // Once the process is gone the same PID no longer answers with the recorded identity, so a reused
        // PID can never be mistaken for the process that was killed.
        assertThat(ProcessHandle.of(outcome.pid()).flatMap(handle -> handle.info().startInstant()))
                .isNotEqualTo(Optional.of(outcome.processStartedAt()));
    }

    @Test
    void anUnresolvableExecutableOrMissingDirectoryIsRefusedBeforeSpawning() {
        assertThat(runner.run(List.of("definitely-not-a-real-binary"), workingDirectory,
                Map.of("PATH", "/usr/bin:/bin"), Duration.ofSeconds(5), null).failureCode())
                .isEqualTo("UNRESOLVED_EXECUTABLE");
        assertThat(runner.run(List.of("/bin/echo", "x"), workingDirectory.resolve("absent"),
                Map.of("PATH", "/usr/bin:/bin"), Duration.ofSeconds(5), null).failureCode())
                .isEqualTo("WORKING_DIRECTORY_MISSING");
        assertThat(runner.run(List.of(), workingDirectory, Map.of(), Duration.ofSeconds(5), null).failureCode())
                .isEqualTo("EMPTY_COMMAND");
    }
}
