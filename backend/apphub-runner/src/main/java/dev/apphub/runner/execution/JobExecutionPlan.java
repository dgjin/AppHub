package dev.apphub.runner.execution;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything one job needs to run, taken from the payload the API froze at enqueue time. The runner never
 * accepts a command, a working directory or an environment from anywhere else, and the working directory is
 * re-anchored inside the project directory here, so a tampered payload cannot escape the registered root.
 */
public record JobExecutionPlan(List<String> command, Path workingDirectory, Map<String, String> environment,
                               Duration timeout) {

    /** Builds a plan or reports why the payload cannot be executed as given. */
    public static Result of(Payload payload, Path projectDirectory, Map<String, String> baselineEnvironment) {
        if (payload.executable() == null || payload.executable().isBlank()) {
            return Result.refused("MISSING_EXECUTABLE");
        }
        if (payload.timeoutSeconds() < 1 || payload.timeoutSeconds() > 86_400) {
            return Result.refused("INVALID_TIMEOUT");
        }
        Path workingDirectory;
        try {
            Path projectRoot = projectDirectory.toRealPath();
            Path resolved = projectRoot.resolve(payload.cwdRelativePath() == null ? "." : payload.cwdRelativePath())
                    .normalize();
            if (!resolved.startsWith(projectRoot)) {
                return Result.refused("WORKING_DIRECTORY_OUTSIDE_PROJECT");
            }
            if (!Files.isDirectory(resolved)) {
                // A missing directory is a payload or environment problem, not an escape attempt.
                return Result.refused("WORKING_DIRECTORY_UNAVAILABLE");
            }
            workingDirectory = resolved.toRealPath();
            if (!workingDirectory.startsWith(projectRoot)) {
                return Result.refused("WORKING_DIRECTORY_OUTSIDE_PROJECT");
            }
        } catch (RuntimeException | java.io.IOException unusable) {
            return Result.refused("WORKING_DIRECTORY_UNAVAILABLE");
        }
        List<String> command = new ArrayList<>();
        command.add(payload.executable());
        for (String argument : payload.argv()) {
            if (argument == null || argument.indexOf('\0') >= 0) {
                return Result.refused("INVALID_ARGUMENT");
            }
            command.add(argument);
        }
        Map<String, String> environment = new LinkedHashMap<>(baselineEnvironment);
        environment.putAll(payload.environment());
        // An empty PATH is still an explicit choice: resolution stays inside the supplied environment only.
        environment.putIfAbsent("PATH", baselineEnvironment.getOrDefault("PATH", "/usr/bin:/bin"));
        return Result.ok(new JobExecutionPlan(List.copyOf(command), workingDirectory, Map.copyOf(environment),
                Duration.ofSeconds(payload.timeoutSeconds())));
    }

    /** The frozen payload fields this runner is willing to read. */
    public record Payload(String executable, List<String> argv, String cwdRelativePath, int timeoutSeconds,
                          Map<String, String> environment) {
    }

    public record Result(JobExecutionPlan plan, String failureCode) {

        static Result ok(JobExecutionPlan plan) {
            return new Result(plan, null);
        }

        static Result refused(String code) {
            return new Result(null, code);
        }

        public boolean usable() {
            return plan != null;
        }
    }
}
