package dev.apphub.runner.execution;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Launches one approved command and reports whether it was confirmed stopped. {@link ProcessRunner} is the
 * only production implementation; the seam exists so the orchestration's "a stop could not be confirmed"
 * branch can be exercised without contriving a process that cannot be killed.
 *
 * <p>{@code onStarted} is called once with the identity of the live child (never a PID read back later), so
 * a log or record can carry what a human needs to verify the process is gone even if the runner itself dies
 * mid-execution.
 */
@FunctionalInterface
public interface ProcessLauncher {
    ProcessRunner.Outcome run(List<String> command, Path workingDirectory, Map<String, String> environment,
                              Duration timeout, Consumer<String> output, BooleanSupplier cancelRequested,
                              Consumer<ProcessRunner.ProcessIdentity> onStarted);
}
