package dev.apphub.core.execution;

import dev.apphub.core.error.DomainException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Append-only job output on disk. Logs never live in the database, so a large stream cannot bloat rows or
 * transactions; a job is addressed by identity and the stored file name is derived, never supplied.
 *
 * <p>One job's output is capped at {@link #DEFAULT_MAX_BYTES} (the confirmed P6-07 budget). A stream that
 * reaches the cap is cut at its byte limit and carries a single truncation marker; every later append is
 * discarded, so a runaway producer fills the disk of one job only up to the cap and the reader is told the
 * output is incomplete rather than silently believing the tail is the end.
 */
public final class JobLogStore {
    /** The confirmed P6-07 budget for one job's output: 50 MiB. */
    public static final long DEFAULT_MAX_BYTES = 50L * 1024 * 1024;
    private static final byte[] TRUNCATION_MARKER = ("\n[apphub] output truncated at the configured size budget; "
            + "further output was discarded\n").getBytes(StandardCharsets.UTF_8);

    private final String configuredDirectory;
    private final long maxBytes;

    public JobLogStore(String configuredDirectory) {
        this(configuredDirectory, DEFAULT_MAX_BYTES);
    }

    /** A non-positive limit is treated as unconfigured and falls back to the budget, never to unlimited. */
    public JobLogStore(String configuredDirectory, long maxBytes) {
        this.configuredDirectory = configuredDirectory;
        this.maxBytes = maxBytes < 1 ? DEFAULT_MAX_BYTES : maxBytes;
    }

    public void append(long jobId, String text) {
        Path file = fileFor(jobId);
        try {
            Files.createDirectories(file.getParent());
            long current = Files.isRegularFile(file) ? Files.size(file) : 0L;
            if (current >= maxBytes) {
                // The cap was reached by an earlier append; only the marker may still be missing when the
                // budget was filled exactly (no discard happened yet, so no marker was written then).
                if (current < maxBytes + TRUNCATION_MARKER.length) {
                    Files.write(file, TRUNCATION_MARKER, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
                return;
            }
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (current + bytes.length <= maxBytes) {
                Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return;
            }
            int head = (int) (maxBytes - current);
            if (head > 0) {
                Files.write(file, java.util.Arrays.copyOf(bytes, head), StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            }
            Files.write(file, TRUNCATION_MARKER, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failure) {
            throw unavailable("The job log could not be written");
        }
    }

    /** Reads at most {@code limitBytes} starting at a byte offset, so paging never loads the whole file. */
    public Chunk read(long jobId, long offset, int limitBytes) {
        Path file = fileFor(jobId);
        if (!Files.isRegularFile(file)) {
            return new Chunk(new byte[0], 0, 0, true);
        }
        try {
            long size = Files.size(file);
            if (offset >= size) {
                return new Chunk(new byte[0], offset, size, true);
            }
            int wanted = (int) Math.min(limitBytes, size - offset);
            byte[] buffer = new byte[wanted];
            java.nio.ByteBuffer target = java.nio.ByteBuffer.wrap(buffer);
            try (var channel = Files.newByteChannel(file, StandardOpenOption.READ)) {
                channel.position(offset);
                while (target.hasRemaining() && channel.read(target) > 0) {
                    // Read until the buffer is full or the file ends.
                }
            }
            int filled = target.position();
            byte[] bytes = filled == buffer.length ? buffer : java.util.Arrays.copyOf(buffer, filled);
            long nextOffset = offset + filled;
            return new Chunk(bytes, nextOffset, size, nextOffset >= size);
        } catch (IOException unreadable) {
            throw unavailable("The job log could not be read");
        }
    }

    public long sizeOf(long jobId) {
        Path file = fileFor(jobId);
        try {
            return Files.isRegularFile(file) ? Files.size(file) : 0L;
        } catch (IOException unreadable) {
            throw unavailable("The job log could not be read");
        }
    }

    /** The file this job's output is appended to; derived from the configured directory, never supplied. */
    public Path fileOf(long jobId) {
        return fileFor(jobId);
    }

    private Path fileFor(long jobId) {
        if (configuredDirectory == null || configuredDirectory.isBlank()) {
            throw unavailable("No job log directory is configured");
        }
        Path root = Path.of(configuredDirectory).toAbsolutePath().normalize();
        Path file = root.resolve(jobId + ".log").normalize();
        if (!file.startsWith(root)) {
            throw unavailable("The job log path left the configured directory");
        }
        return file;
    }

    private static DomainException unavailable(String detail) {
        return new DomainException(503, "LOG_STORE_UNAVAILABLE", detail + ".");
    }

    /** Raw bytes plus how far the reader got, so the caller can build the next cursor. */
    public record Chunk(byte[] bytes, long nextOffset, long totalBytes, boolean endOfFile) {
    }
}
