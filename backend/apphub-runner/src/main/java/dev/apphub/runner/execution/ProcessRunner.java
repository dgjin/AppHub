package dev.apphub.runner.execution;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Runs one approved command with an explicit argv list. There is no shell anywhere in this path: the
 * executable and every argument are passed as separate elements, so metacharacters inside a value can never
 * become a second command. The child receives only the environment it is given, never the runner's own.
 *
 * <p>A stop is only ever reported as confirmed when the process was actually reaped: the runner destroys the
 * {@link ProcessHandle} it created (never a PID read from a database), kills the descendants it observed
 * first, and checks again afterwards. A process that could not be confirmed stopped yields no terminal
 * verdict, so a caller cannot mistake it for a clean cancel or timeout.
 */
public final class ProcessRunner implements ProcessLauncher {
    private static final long CANCEL_POLL_MILLIS = 250;

    public Outcome run(List<String> command, Path workingDirectory, Map<String, String> environment,
                       Duration timeout, Consumer<String> output) {
        return run(command, workingDirectory, environment, timeout, output, () -> false, null);
    }

    public Outcome run(List<String> command, Path workingDirectory, Map<String, String> environment,
                       Duration timeout, Consumer<String> output, BooleanSupplier cancelRequested) {
        return run(command, workingDirectory, environment, timeout, output, cancelRequested, null);
    }

    @Override
    public Outcome run(List<String> command, Path workingDirectory, Map<String, String> environment,
                       Duration timeout, Consumer<String> output, BooleanSupplier cancelRequested,
                       Consumer<ProcessIdentity> onStarted) {
        if (command == null || command.isEmpty()) {
            return Outcome.failed("EMPTY_COMMAND");
        }
        if (workingDirectory == null || !Files.isDirectory(workingDirectory)) {
            return Outcome.failed("WORKING_DIRECTORY_MISSING");
        }
        Path executable = resolveExecutable(command.getFirst(), environment);
        if (executable == null) {
            return Outcome.failed("UNRESOLVED_EXECUTABLE");
        }
        List<String> resolved = new ArrayList<>(command);
        resolved.set(0, executable.toString());

        ProcessBuilder builder = new ProcessBuilder(resolved).directory(workingDirectory.toFile())
                .redirectErrorStream(true);
        // The child starts from nothing: only explicitly supplied variables exist, so no runner secret or
        // ambient credential can leak into a job.
        builder.environment().clear();
        builder.environment().putAll(environment);

        long startedAt = System.nanoTime();
        Process process;
        try {
            process = builder.start();
        } catch (IOException notStarted) {
            return Outcome.failed("SPAWN_FAILED");
        }
        // Identity is captured from the live handle, so a later check cannot be fooled by PID reuse.
        long pid = process.pid();
        Instant processStartedAt = process.info().startInstant().orElse(null);
        if (onStarted != null) {
            onStarted.accept(new ProcessIdentity(pid, processStartedAt));
        }
        Thread pump = new Thread(() -> pump(process, output), "apphub-runner-output");
        pump.setDaemon(true);
        pump.start();

        long deadlineNanos = startedAt + Math.max(1, timeout.toMillis()) * 1_000_000L;
        boolean finished = false;
        boolean timedOut = false;
        boolean cancelled = false;
        long lastCancelCheck = System.nanoTime();
        while (true) {
            try {
                if (process.waitFor(CANCEL_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    finished = true;
                    break;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                destroyTree(process);
                return Outcome.failed("INTERRUPTED");
            }
            long now = System.nanoTime();
            if (now - lastCancelCheck >= CANCEL_POLL_MILLIS * 1_000_000L) {
                lastCancelCheck = now;
                if (cancelRequested.getAsBoolean()) {
                    cancelled = true;
                    break;
                }
            }
            if (now >= deadlineNanos) {
                timedOut = true;
                break;
            }
        }

        boolean killConfirmed = false;
        long descendantsRemaining = 0;
        if (cancelled || timedOut) {
            killConfirmed = destroyTree(process);
            descendantsRemaining = process.descendants().count();
        }
        try {
            pump.join(5_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        long durationMillis = (System.nanoTime() - startedAt) / 1_000_000;
        String failureCode = null;
        if (cancelled) {
            failureCode = killConfirmed ? "CANCELLED" : "CANCEL_UNCONFIRMED";
        } else if (timedOut) {
            failureCode = killConfirmed ? "TIMED_OUT" : "TIMEOUT_UNCONFIRMED";
        }
        return new Outcome(true, timedOut, cancelled, finished ? process.exitValue() : null, durationMillis,
                killConfirmed, pid, processStartedAt, descendantsRemaining, failureCode);
    }

    /**
     * Kills the observed descendants before the parent and waits for the parent to be reaped. Only handles
     * obtained from this process are destroyed, so an unrelated process is never signalled.
     */
    private static boolean destroyTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            return process.waitFor(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Resolves a bare executable name against the supplied PATH only, so resolution never depends on the
     * runner's ambient environment. Shared with {@link ServiceLauncher}, where the same rule must hold.
     */
    static Path resolveExecutable(String executable, Map<String, String> environment) {
        if (executable == null || executable.isBlank()) {
            return null;
        }
        Path direct = Path.of(executable);
        if (direct.isAbsolute()) {
            return Files.isExecutable(direct) ? direct : null;
        }
        String path = environment.getOrDefault("PATH", "");
        for (String directory : path.split(":")) {
            if (directory.isBlank()) {
                continue;
            }
            Path candidate = Path.of(directory).resolve(executable);
            if (Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static void pump(Process process, Consumer<String> output) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (output != null) {
                    output.accept(line + System.lineSeparator());
                }
            }
        } catch (IOException closed) {
            // The stream ends when the process dies; nothing else to report here.
        }
    }

    /**
     * The identity of the live child, taken from the handle at spawn time. {@code startedAt} may be {@code null}
     * if the platform does not expose a start instant; it is never read back from a PID later.
     */
    public record ProcessIdentity(long pid, Instant startedAt) {
    }

    /** Kept explicit so callers cannot mistake a launch for a completion. */
    public record Outcome(boolean started, boolean timedOut, boolean cancelled, Integer exitCode,
                          long durationMillis, boolean killConfirmed, long pid, Instant processStartedAt,
                          long descendantsRemaining, String failureCode) {

        static Outcome failed(String code) {
            return new Outcome(false, false, false, null, 0L, false, -1L, null, 0L, code.toUpperCase(Locale.ROOT));
        }

        public boolean succeeded() {
            return started && !timedOut && !cancelled && exitCode != null && exitCode == 0;
        }

        /** True only when the process is gone and no observed descendant is still alive. */
        public boolean stoppedForCertain() {
            return killConfirmed && descendantsRemaining == 0;
        }
    }
}
