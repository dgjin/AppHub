package dev.apphub.api.execution;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.execution.ExecutionJob;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.execution.JobLogStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Paged, redacted job output. Every chunk re-checks project authorization, the cursor is an opaque signed
 * offset bound to one job and expiring, and redaction happens before the bytes are counted against the limit.
 */
@Service
public class JobLogService {
    // The key may be embedded in an identifier such as API_TOKEN, so surrounding word characters are allowed.
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)([A-Za-z0-9_.-]*(?:password|passwd|secret|token|api[_-]?key|credential|authorization)"
                    + "[A-Za-z0-9_.-]*)\\s*[:=]\\s*\\S+");
    private static final Pattern BEARER = Pattern.compile("(?i)\\bbearer\\s+\\S+");
    private static final Pattern PRIVATE_KEY =
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----");
    private static final String REDACTED = "[redacted]";

    private final ExecutionJobRepository jobs;
    private final JobLogStore logs;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final LogProperties properties;

    public JobLogService(ExecutionJobRepository jobs, JobLogStore logs,
                         ProjectAuthorizationService authorization, ActorService actors, LogProperties properties) {
        this.jobs = jobs;
        this.logs = logs;
        this.authorization = authorization;
        this.actors = actors;
        this.properties = properties;
    }

    @Transactional(readOnly = true)
    public LogChunk chunk(long jobId, String cursor, int limitBytes) {
        ExecutionJob job = jobs.findById(jobId)
                .orElseThrow(() -> new DomainException(404, "JOB_NOT_FOUND", "The job was not found."));
        requireVisible(job);
        if (limitBytes < 1 || limitBytes > 65_536) {
            throw new DomainException(400, "INVALID_REQUEST", "limitBytes must be between 1 and 65536.");
        }
        long offset = cursor == null || cursor.isBlank() ? 0 : offsetOf(cursor, jobId);
        JobLogStore.Chunk raw = logs.read(jobId, offset, limitBytes);
        String redacted = redact(new String(raw.bytes(), StandardCharsets.UTF_8));
        byte[] safe = redacted.getBytes(StandardCharsets.UTF_8);
        // Redaction can change the length, so the returned chunk is trimmed to the requested bound.
        if (safe.length > limitBytes) {
            safe = java.util.Arrays.copyOf(safe, limitBytes);
        }
        boolean endOfFile = raw.endOfFile();
        String next = endOfFile ? null : cursorFor(jobId, raw.nextOffset());
        return new LogChunk(Long.toString(jobId), new String(safe, StandardCharsets.UTF_8), next, endOfFile,
                !endOfFile, safe.length);
    }

    /**
     * The newest bounded, redacted tail of one job's output, used only to derive AI context on the server.
     * Authorization and redaction are identical to a normal read; {@code truncated} is true when the file
     * start or the byte bound cut the tail short, so callers never present a partial log as complete.
     */
    @Transactional(readOnly = true)
    public LogTail tail(long jobId, int limitBytes) {
        ExecutionJob job = jobs.findById(jobId)
                .orElseThrow(() -> new DomainException(404, "JOB_NOT_FOUND", "The job was not found."));
        requireVisible(job);
        long size = logs.sizeOf(jobId);
        long offset = Math.max(0, size - limitBytes);
        JobLogStore.Chunk raw = logs.read(jobId, offset, limitBytes);
        String redacted = redact(new String(raw.bytes(), StandardCharsets.UTF_8));
        byte[] safe = redacted.getBytes(StandardCharsets.UTF_8);
        boolean trimmed = safe.length > limitBytes;
        if (trimmed) {
            safe = java.util.Arrays.copyOf(safe, limitBytes);
        }
        return new LogTail(new String(safe, StandardCharsets.UTF_8), offset > 0 || trimmed);
    }

    /** Secrets are stripped before any byte of output is returned, regardless of who is asking. */
    private static String redact(String text) {
        String withoutKeys = PRIVATE_KEY.matcher(text).replaceAll(REDACTED);
        String withoutBearers = BEARER.matcher(withoutKeys).replaceAll("Bearer " + REDACTED);
        return SECRET_ASSIGNMENT.matcher(withoutBearers).replaceAll(match -> match.group(1) + "=" + REDACTED);
    }

    private void requireVisible(ExecutionJob job) {
        Long actorId = actors.currentUserId();
        if (job.getProjectId() == null) {
            // A root scan has no project; only an administrator may read its output.
            actors.requireAdmin();
            return;
        }
        authorization.require(actorId, job.getProjectId(), ProjectAction.VIEW);
    }

    private String cursorFor(long jobId, long offset) {
        long expiresAt = System.currentTimeMillis() + properties.cursorTtlSeconds() * 1_000L;
        String payload = jobId + ":" + expiresAt + ":" + offset;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((payload + ":" + sign(payload)).getBytes(StandardCharsets.UTF_8));
    }

    private long offsetOf(String cursor, long jobId) {
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            throw expired();
        }
        String[] parts = decoded.split(":");
        if (parts.length != 4) {
            throw expired();
        }
        try {
            long cursorJob = Long.parseLong(parts[0]);
            long expiresAt = Long.parseLong(parts[1]);
            long offset = Long.parseLong(parts[2]);
            // A cursor is bound to one job, and an expired one is refused instead of skipping output.
            if (cursorJob != jobId || expiresAt < System.currentTimeMillis()
                    || !sign(parts[0] + ":" + parts[1] + ":" + parts[2]).equals(parts[3])) {
                throw expired();
            }
            return offset;
        } catch (NumberFormatException malformed) {
            throw expired();
        }
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(properties.cursorKeyBytes(), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HmacSHA256 is required", impossible);
        }
    }

    private static DomainException expired() {
        return new DomainException(409, "CURSOR_EXPIRED",
                "The log cursor is invalid, expired or belongs to another job; restart paging.");
    }

    public record LogChunk(String jobId, String text, String nextCursor, boolean eof, boolean truncated,
                           int returnedBytes) {
    }

    /** Redacted newest tail plus whether the bound or the file start cut it short. */
    public record LogTail(String text, boolean truncated) {
    }
}
