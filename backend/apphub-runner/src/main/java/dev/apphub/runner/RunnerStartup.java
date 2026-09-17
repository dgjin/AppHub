package dev.apphub.runner;

import dev.apphub.runner.execution.RunnerJobLoop;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Reconciles abandoned work before this runner claims anything, and - when the drive loop is enabled -
 * keeps claiming and executing work until the process is asked to stop. Without a configured identity the
 * runner stays inert, so a bare process never leases or executes work by accident.
 *
 * <p>With {@code apphub.runner.drive-loop=false} this stays the one-shot lifecycle: reconcile, log, exit.
 * That mode exists for the packaged-artifact verification, which asserts a clean non-web startup and
 * normal exit. Production runs the loop: the heartbeat must first prove the identity is registered
 * (fail-closed), then passes run continuously with a bounded idle wait between them.
 *
 * <p>Shutdown is graceful by contract: SIGTERM stops new claims after the pass in flight finishes (a child
 * already spawned always runs to its own end), the heartbeat records a stopped runner, and the process
 * exits. A pass that fails - an unreachable database, a refused claim - is logged and retried after the
 * idle interval instead of crashing the service, because every lease decision is re-derived from the
 * database clock on the next pass.
 */
@Component
@ConditionalOnProperty(prefix = "apphub.runner", name = "identity")
public class RunnerStartup implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(RunnerStartup.class);

    private final RunnerJobLoop loop;
    private final RunnerProperties properties;
    private final RunnerHeartbeat heartbeat;
    private volatile boolean running = true;

    public RunnerStartup(RunnerJobLoop loop, RunnerProperties properties, RunnerHeartbeat heartbeat) {
        this.loop = loop;
        this.properties = properties;
        this.heartbeat = heartbeat;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<Long> frozen = loop.reconcile();
        LOG.info("Runner {} reconciled {} expired lease(s) before claiming work.", properties.identity(),
                frozen.size());
        if (!properties.driveLoop()) {
            LOG.info("Runner {} drive loop is disabled (apphub.runner.drive-loop=false); reconcile-only"
                    + " lifecycle, exiting.", properties.identity());
            return;
        }
        heartbeat.requireRegistered();
        heartbeat.start();
        LOG.info("Runner {} drive loop started (idle interval {}s).", properties.identity(),
                properties.idleIntervalSeconds());
        drive();
    }

    private void drive() {
        while (running) {
            try {
                RunnerJobLoop.PassReport report = loop.runOnce();
                if (report.claimed() > 0) {
                    LOG.info("Runner {} pass: claimed={} succeeded={} failed={} frozen={} unsupported={}",
                            properties.identity(), report.claimed(), report.succeeded().size(),
                            report.failed().size(), report.frozen().size(), report.unsupported().size());
                }
                // An idle pass waits; a busy pass continues immediately with the next claim.
                if (report.claimed() == 0 && !waitBeforeNextPass()) {
                    return;
                }
            } catch (RuntimeException failure) {
                LOG.error("Runner {} pass failed; retrying in {}s.", properties.identity(),
                        properties.idleIntervalSeconds(), failure);
                if (!waitBeforeNextPass()) {
                    return;
                }
            }
        }
    }

    /** Waits one idle interval; false means the wait was interrupted, so the loop must end. */
    private boolean waitBeforeNextPass() {
        try {
            Thread.sleep(Duration.ofSeconds(properties.idleIntervalSeconds()));
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        heartbeat.stop();
        LOG.info("Runner {} stopping: no further work will be claimed.", properties.identity());
    }
}
