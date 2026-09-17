package dev.apphub.runner.execution;

import dev.apphub.core.execution.ManagedProcessVerifier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Spawns one managed long-running service from an approved start plan and captures the full process
 * identity (PID, start instant, boot id, process group) from the live handle before anything may claim
 * it started. The service is not waited on: its output is appended straight to the job log file by the
 * operating system, so the record survives even if the runner exits. A launch whose identity cannot be
 * captured is discarded before it is reported, and a discard that cannot be confirmed is reported as an
 * unconfirmed launch instead of a clean failure.
 */
public final class ServiceLauncher {
    private static final Duration PS_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DISCARD_TIMEOUT = Duration.ofSeconds(10);

    /** The full identity of the spawned service, taken from the live handle, never read back from a PID. */
    public record Started(long pid, Instant processStartedAt, String hostBootId, long processGroupId) {
    }

    /** Either the identity of a live service or the code of a launch that left nothing running. */
    public record Outcome(Started started, String failureCode) {

        public boolean ok() {
            return started != null;
        }
    }

    public Outcome launch(List<String> command, Path workingDirectory, Map<String, String> environment,
                          Path outputFile) {
        if (command == null || command.isEmpty()) {
            return new Outcome(null, "EMPTY_COMMAND");
        }
        if (workingDirectory == null || !Files.isDirectory(workingDirectory)) {
            return new Outcome(null, "WORKING_DIRECTORY_MISSING");
        }
        Path executable = ProcessRunner.resolveExecutable(command.getFirst(), environment);
        if (executable == null) {
            return new Outcome(null, "UNRESOLVED_EXECUTABLE");
        }
        try {
            Files.createDirectories(outputFile.toAbsolutePath().getParent());
        } catch (IOException | RuntimeException unavailable) {
            return new Outcome(null, "OUTPUT_UNAVAILABLE");
        }
        List<String> resolved = new ArrayList<>(command);
        resolved.set(0, executable.toString());
        ProcessBuilder builder = new ProcessBuilder(resolved).directory(workingDirectory.toFile())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(outputFile.toFile()));
        // The service starts from nothing: only the explicitly supplied baseline environment exists.
        builder.environment().clear();
        builder.environment().putAll(environment);
        Process process;
        try {
            process = builder.start();
        } catch (IOException notStarted) {
            return new Outcome(null, "SPAWN_FAILED");
        }
        Instant startedAt = process.info().startInstant().orElse(null);
        if (startedAt == null) {
            // Without the start instant a reused PID could never be told apart from this service.
            return new Outcome(null, discard(process, "PROCESS_IDENTITY_UNAVAILABLE"));
        }
        Long processGroupId = processGroupIdOf(process.pid(), environment);
        if (processGroupId == null) {
            return new Outcome(null, discard(process, "PROCESS_GROUP_UNAVAILABLE"));
        }
        String hostBootId = ManagedProcessVerifier.currentBootId().orElse("no-boot-id");
        return new Outcome(new Started(process.pid(), startedAt, hostBootId, processGroupId), null);
    }

    /**
     * Reads the process group with the platform tool; a missing tool, a failed query or an unparsable
     * answer all mean the identity is incomplete, which the caller must treat as a failed launch.
     */
    private static Long processGroupIdOf(long pid, Map<String, String> environment) {
        Path ps = firstExecutable("/bin/ps", "/usr/bin/ps");
        if (ps == null) {
            return null;
        }
        ProcessBuilder builder = new ProcessBuilder(ps.toString(), "-o", "pgid=", "-p", Long.toString(pid));
        builder.environment().clear();
        builder.environment().putAll(environment);
        try {
            Process tool = builder.start();
            if (!tool.waitFor(PS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS) || tool.exitValue() != 0) {
                tool.destroyForcibly();
                return null;
            }
            long pgid = Long.parseLong(new String(tool.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .trim());
            return pgid > 0 ? pgid : null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static Path firstExecutable(String... candidates) {
        for (String candidate : candidates) {
            Path path = Path.of(candidate);
            if (Files.isExecutable(path)) {
                return path;
            }
        }
        return null;
    }

    /** A launch that cannot be recorded must leave nothing running; an unconfirmed discard says so. */
    private static String discard(Process process, String failureCode) {
        List<ProcessHandle> descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            boolean gone = process.waitFor(DISCARD_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                    && descendants.stream().noneMatch(ProcessHandle::isAlive);
            return gone ? failureCode : "LAUNCH_UNCONFIRMED";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "LAUNCH_UNCONFIRMED";
        }
    }
}
