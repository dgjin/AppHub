package dev.apphub.core.execution;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The probe primitive against real sockets: only a live 2xx answer from the registered loopback path can
 * become UP. Redirects are never followed, every failure yields DOWN with a machine-readable code, and an
 * unsafe or unusable destination is refused before any connection is attempted.
 */
class HealthProbeTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    private final HealthProbe probe = new HealthProbe();
    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void stopServers() {
        servers.forEach(server -> server.stop(0));
        servers.clear();
    }

    @Test
    void upWhenTheRegisteredPathAnswersWith2xx() throws IOException {
        int port = answeringServer(200, "{\"status\":\"ok\"}", null);

        HealthProbe.ProbeResult result = probe.probe(port, "/health", TIMEOUT);

        assertThat(result.status()).isEqualTo("UP");
        assertThat(result.errorCode()).isNull();
        assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0);
        assertThat(result.checkedAt()).isNotNull();
    }

    @Test
    void downWhenThePathAnswersOutside2xx() throws IOException {
        int port = answeringServer(503, "unavailable", null);

        HealthProbe.ProbeResult result = probe.probe(port, "/health", TIMEOUT);

        assertThat(result.status()).isEqualTo("DOWN");
        assertThat(result.errorCode()).isEqualTo("HTTP_503");
        assertThat(result.checkedAt()).isNotNull();
    }

    @Test
    void downWhenNothingListensOnTheRegisteredPort() throws IOException {
        int port = reservedFreePort();

        HealthProbe.ProbeResult result = probe.probe(port, "/health", TIMEOUT);

        assertThat(result.status()).isEqualTo("DOWN");
        assertThat(result.errorCode()).isEqualTo("CONNECTION_REFUSED");
    }

    @Test
    void downWhenTheAnswerTakesLongerThanTheRegisteredTimeout() throws IOException {
        int port = answeringServer(200, "late", Duration.ofSeconds(5));

        HealthProbe.ProbeResult result = probe.probe(port, "/health", Duration.ofMillis(300));

        assertThat(result.status()).isEqualTo("DOWN");
        assertThat(result.errorCode()).isEqualTo("PROBE_TIMEOUT");
    }

    @Test
    void aRedirectIsNeverFollowedAndCountsAsNot2xx() throws IOException {
        // The redirect target would answer 200; following it would turn a redirecting service into a fake UP.
        int healthyTarget = answeringServer(200, "ok", null);
        int redirecting = answeringServer(302, "moved", null,
                "http://127.0.0.1:" + healthyTarget + "/health");

        HealthProbe.ProbeResult result = probe.probe(redirecting, "/health", TIMEOUT);

        assertThat(result.status()).isEqualTo("DOWN");
        assertThat(result.errorCode()).isEqualTo("HTTP_302");
    }

    @Test
    void hostileRedirectLocationsAreNeverFollowedByTheProbe() throws IOException {
        // Every one of these is a classic SSRF pivot; the probe must only record the registered service's
        // own non-2xx answer and never dereference any of them.
        for (String location : new String[]{"http://169.254.169.254/latest/meta-data/",
                "file:///etc/passwd", "https://metadata.example.invalid/health", "//evil.example/health"}) {
            int redirecting = answeringServer(307, "moved", null, location);

            HealthProbe.ProbeResult result = probe.probe(redirecting, "/health", TIMEOUT);

            assertThat(result.status()).as("location " + location).isEqualTo("DOWN");
            assertThat(result.errorCode()).as("location " + location).isEqualTo("HTTP_307");
        }
    }

    @Test
    void everyRequestGoesToTheRegisteredLoopbackDestinationOnly() throws IOException {
        AtomicReference<String> hostHeader = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "probe-test-server");
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/", exchange -> {
            hostHeader.set(exchange.getRequestHeaders().getFirst("Host"));
            path.set(exchange.getRequestURI().getRawPath());
            byte[] bytes = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream response = exchange.getResponseBody()) {
                response.write(bytes);
            }
        });
        server.start();
        servers.add(server);
        int port = server.getAddress().getPort();

        HealthProbe.ProbeResult result = probe.probe(port, "/deep/nested/health", TIMEOUT);

        // The caller names a port and a path, never a host: the request landed on loopback with that path.
        assertThat(result.status()).isEqualTo("UP");
        assertThat(hostHeader.get()).isEqualTo("127.0.0.1:" + port);
        assertThat(path.get()).isEqualTo("/deep/nested/health");
    }

    @Test
    void registrationAcceptsExactlyThePathsTheProbeCouldAttempt() throws IOException {
        // Registration and the probe must share one rule: nothing can be registered that the probe would
        // then refuse before attempting, so a stored health path always describes a real probe attempt.
        int port = answeringServer(200, "ok", null);
        for (String path : new String[]{"/health", "/deep/nested/health", "/health.json", "health", "",
                "//evil.example/health", "/http://169.254.169.254/", "/x?y=1", "/x#fragment", "/x y", "/x\ty",
                "/x\\y", "/x\u0000y", "/x\u001fy", null}) {
            HealthProbe.ProbeResult result = probe.probe(port, path, TIMEOUT);
            boolean refusedBeforeAttempt = "INVALID_PROBE_TARGET".equals(result.errorCode());
            assertThat(refusedBeforeAttempt).as("path " + String.valueOf(path))
                    .isEqualTo(!HealthProbe.isValidHealthPath(path));
        }
    }

    @Test
    void unsafeOrUnusableProbeTargetsAreRefusedAsInvalid() {
        for (String path : new String[]{"health", "http:", "http://evil.example/health", "//evil.example/health",
                "/x?y=1", "/x#frag", "/x\n", "/x y", "/health{bad}"}) {
            HealthProbe.ProbeResult result = probe.probe(8080, path, TIMEOUT);
            assertThat(result.status()).as("path " + path).isEqualTo("DOWN");
            assertThat(result.errorCode()).as("path " + path).isEqualTo("INVALID_PROBE_TARGET");
            assertThat(result.latencyMs()).as("path " + path).isZero();
        }
        assertThat(probe.probe(0, "/health", TIMEOUT).errorCode()).isEqualTo("INVALID_PROBE_TARGET");
        assertThat(probe.probe(70000, "/health", TIMEOUT).errorCode()).isEqualTo("INVALID_PROBE_TARGET");
        assertThat(probe.probe(8080, null, TIMEOUT).errorCode()).isEqualTo("INVALID_PROBE_TARGET");
        assertThat(probe.probe(8080, "/health", Duration.ZERO).errorCode()).isEqualTo("INVALID_PROBE_TARGET");
        assertThat(probe.probe(8080, "/health", Duration.ofSeconds(-1)).errorCode())
                .isEqualTo("INVALID_PROBE_TARGET");
    }

    /** Binds an ephemeral loopback port that answers the given status, optionally after a delay. */
    private int answeringServer(int status, String body, Duration delay) throws IOException {
        return answeringServer(status, body, delay, null);
    }

    private int answeringServer(int status, String body, Duration delay, String location) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Daemon threads: a handler that is still sleeping must never keep the test JVM alive.
        server.setExecutor(Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "probe-test-server");
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/", exchange -> {
            if (delay != null) {
                try {
                    Thread.sleep(delay.toMillis());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (location != null) {
                exchange.getResponseHeaders().set("Location", location);
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream response = exchange.getResponseBody()) {
                response.write(bytes);
            }
        });
        server.start();
        servers.add(server);
        return server.getAddress().getPort();
    }

    /** A port that was bound and released again, so nothing listens on it while the probe runs. */
    private static int reservedFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
