package dev.apphub.core.execution;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Stops a managed process tree, but only after the instance record's identity is verified against the
 * live process: a bare PID never authorises a signal. The verified tree receives TERM first and KILL
 * after a grace period, and the stop is confirmed only once every captured process is observed gone. A
 * record without identity, or a tree that survives both graces, is never reported as stopped - the
 * caller must freeze the target instead. A PID now carried by a different process (reuse or another
 * boot) means the recorded managed process is already gone: that is a confirmed stop for the record,
 * and the stranger is never signalled. Signals follow the verified tree only; no process is ever
 * selected by port or by name.
 */
public final class ManagedProcessStopper {

    /** How long the verified tree may run after TERM before the stop escalates to KILL. */
    static final Duration TERMINATE_GRACE = Duration.ofSeconds(10);
    /** How long the tree may run after KILL before the stop is reported unconfirmed. */
    static final Duration KILL_GRACE = Duration.ofSeconds(10);
    private static final long POLL_MILLIS = 100;

    public static final String ERROR_IDENTITY_MISSING = "STOP_IDENTITY_MISSING";
    public static final String ERROR_UNCONFIRMED = "STOP_UNCONFIRMED";

    private ManagedProcessStopper() {
    }

    public enum Outcome {
        /** No live process carries the recorded PID: the stop is already true. */
        ALREADY_EXITED,
        /** The record carries no usable identity, so no process may be signalled. */
        IDENTITY_MISSING,
        /** The recorded process is gone and its PID now belongs to a different process, which was not touched. */
        IDENTITY_MISMATCH,
        /** The verified tree exited within the graces; every captured process was observed gone. */
        STOPPED,
        /** The tree survived TERM and KILL; the target must be frozen, never reported stopped. */
        STOP_UNCONFIRMED
    }

    public record Result(Outcome outcome, boolean confirmed, String errorCode) {
    }

    /**
     * Stops the process recorded by the instance identity columns. The record must carry the start
     * instant; without it a reused PID could not be told apart from the managed process, so nothing is
     * signalled at all.
     */
    public static Result stop(Long pid, Instant recordedStartedAt, String recordedHostBootId) {
        if (pid == null || pid <= 0 || recordedStartedAt == null) {
            return new Result(Outcome.IDENTITY_MISSING, false, ERROR_IDENTITY_MISSING);
        }
        return switch (ManagedProcessVerifier.verify(pid, recordedStartedAt, recordedHostBootId)) {
            case EXITED -> new Result(Outcome.ALREADY_EXITED, true, null);
            // A different live process at the recorded PID can only exist after the recorded one died.
            case IDENTITY_MISMATCH -> new Result(Outcome.IDENTITY_MISMATCH, true, null);
            case ALIVE -> terminate(pid);
        };
    }

    private static Result terminate(long pid) {
        ProcessHandle root = ProcessHandle.of(pid).orElse(null);
        if (root == null || !root.isAlive()) {
            // Raced with an exit between verification and signalling: nothing is left to stop.
            return new Result(Outcome.ALREADY_EXITED, true, null);
        }
        Set<ProcessHandle> tree = new LinkedHashSet<>();
        tree.add(root);
        root.descendants().forEach(tree::add);
        signal(root, tree, false);
        if (awaitGone(tree, TERMINATE_GRACE)) {
            return new Result(Outcome.STOPPED, true, null);
        }
        // The root may still have forked while it ignored TERM: re-enumerate before the hard kill.
        Set<ProcessHandle> remaining = new LinkedHashSet<>();
        tree.stream().filter(ProcessHandle::isAlive).forEach(remaining::add);
        root.descendants().forEach(remaining::add);
        signal(root, remaining, true);
        return awaitGone(remaining, KILL_GRACE)
                ? new Result(Outcome.STOPPED, true, null)
                : new Result(Outcome.STOP_UNCONFIRMED, false, ERROR_UNCONFIRMED);
    }

    /** Sends one signal to every captured process, descendants first, so the root cannot outlive them. */
    private static void signal(ProcessHandle root, Set<ProcessHandle> tree, boolean forcible) {
        for (ProcessHandle handle : tree) {
            if (handle.pid() != root.pid()) {
                signalOne(handle, forcible);
            }
        }
        signalOne(root, forcible);
    }

    private static void signalOne(ProcessHandle handle, boolean forcible) {
        try {
            if (forcible) {
                handle.destroyForcibly();
            } else {
                handle.destroy();
            }
        } catch (RuntimeException refused) {
            // A signal that cannot be delivered leaves the process alive; the polling decides the outcome.
        }
    }

    private static boolean awaitGone(Set<ProcessHandle> tree, Duration grace) {
        long deadline = System.nanoTime() + grace.toNanos();
        while (true) {
            if (tree.stream().noneMatch(ProcessHandle::isAlive)) {
                return true;
            }
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException interrupted) {
                // An interrupted wait never observed the exit: the stop stays unconfirmed.
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }
}
