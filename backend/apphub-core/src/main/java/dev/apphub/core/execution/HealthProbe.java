package dev.apphub.core.execution;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * One real HTTP probe against a registered loopback service. The destination is fixed by the approved port
 * and health path - never a caller-supplied URL - and redirects are never followed, so a probe can only
 * observe the registered service itself. Only a 2xx answer from the live socket becomes UP; every other
 * outcome is DOWN with a machine-readable code. There is no other way to produce health from this class.
 */
public final class HealthProbe {
    /** The registered path shape: rooted, no scheme/authority tricks, no query, fragment or control bytes. */
    private static final Pattern SAFE_PATH = Pattern.compile("^/(?!/)[^\\u0000-\\u001F?#\\\\\\s]*$");

    private final HttpClient client;

    public HealthProbe() {
        this.client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** Whether a registered health path is one this probe could ever attempt: rooted, no authority tricks,
     * no whitespace, control bytes, query or fragment. Registration applies exactly this rule. */
    public static boolean isValidHealthPath(String healthPath) {
        return healthPath != null && SAFE_PATH.matcher(healthPath).matches();
    }

    /** Whether port, path and timeout describe a probe this class is allowed to attempt at all. */
    public static boolean isValidTarget(int port, String healthPath, Duration timeout) {
        return port >= 1 && port <= 65535 && isValidHealthPath(healthPath)
                && timeout != null && !timeout.isZero() && !timeout.isNegative();
    }

    /** Measures one probe attempt; the result always carries the observation time of a real attempt. */
    public ProbeResult probe(int port, String healthPath, Duration timeout) {
        if (!isValidTarget(port, healthPath, timeout)) {
            return new ProbeResult("DOWN", 0L, "INVALID_PROBE_TARGET", Instant.now());
        }
        URI destination;
        try {
            destination = URI.create("http://127.0.0.1:" + port + healthPath);
        } catch (IllegalArgumentException unusable) {
            return new ProbeResult("DOWN", 0L, "INVALID_PROBE_TARGET", Instant.now());
        }
        HttpRequest request = HttpRequest.newBuilder(destination).timeout(timeout).GET().build();
        long startedNanos = System.nanoTime();
        try {
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            long latencyMs = elapsedMillis(startedNanos);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return new ProbeResult("UP", latencyMs, null, Instant.now());
            }
            // A redirect is not an answer from the service: it is never followed, only recorded as not-2xx.
            return new ProbeResult("DOWN", latencyMs, "HTTP_" + response.statusCode(), Instant.now());
        } catch (HttpTimeoutException timedOut) {
            return new ProbeResult("DOWN", elapsedMillis(startedNanos), "PROBE_TIMEOUT", Instant.now());
        } catch (ConnectException refused) {
            return new ProbeResult("DOWN", elapsedMillis(startedNanos), "CONNECTION_REFUSED", Instant.now());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new ProbeResult("DOWN", elapsedMillis(startedNanos), "PROBE_INTERRUPTED", Instant.now());
        } catch (IOException failed) {
            return new ProbeResult("DOWN", elapsedMillis(startedNanos), "PROBE_FAILED", Instant.now());
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    /** A real measurement: the status, its latency, a failure code and the observation instant. */
    public record ProbeResult(String status, long latencyMs, String errorCode, Instant checkedAt) {
    }
}
