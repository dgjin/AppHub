package dev.apphub.apitest;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Session-bound HTTP client for integration tests: keeps the APPHUB_SESSION cookie, fetches CSRF tokens
 * and issues JSON/form requests the same way a browser would. Lives outside the production packages.
 */
public final class HttpBrowser implements AutoCloseable {
    private final int port;
    private final ObjectMapper json;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies)
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

    public HttpBrowser(int port, ObjectMapper json) {
        this.port = port;
        this.json = json;
    }

    public record Token(String token, String headerName) {
    }

    public HttpResponse<String> get(String path) throws Exception {
        return send("GET", path, null, "", null);
    }

    public Token csrf() throws Exception {
        HttpResponse<String> response = get("/api/v1/auth/csrf");
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(response.body());
        return new Token(body.path("token").asText(), body.path("headerName").asText());
    }

    public HttpResponse<String> login(String username, String password) throws Exception {
        return login(username, password, csrf());
    }

    public HttpResponse<String> login(String username, String password, Token token) throws Exception {
        String body = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        return send("POST", "/api/v1/auth/login", "application/x-www-form-urlencoded", body, token);
    }

    public HttpResponse<String> json(String method, String path, Map<String, ?> body, Token token) throws Exception {
        return json(method, path, body, token, null);
    }

    public HttpResponse<String> json(String method, String path, Map<String, ?> body, Token token, String ifMatch)
            throws Exception {
        return send(method, path, body == null ? null : "application/json",
                body == null ? "" : json.writeValueAsString(body), token, null, ifMatch);
    }

    public HttpResponse<String> send(String method, String path, String contentType, String body, Token token)
            throws Exception {
        return send(method, path, contentType, body, token, null, null);
    }

    public HttpResponse<String> send(String method, String path, String contentType, String body, Token token,
                                     String idempotencyKey, String ifMatch) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        if (ifMatch != null) {
            request.header("If-Match", ifMatch);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        if (token != null) {
            request.header(token.headerName(), token.token());
        }
        request.method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Raw-byte request for uploads and binary reads; a null body sends no body at all. */
    public HttpResponse<byte[]> bytes(String method, String path, String contentType, byte[] body, Token token,
                                      String ifMatch) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        if (ifMatch != null) {
            request.header("If-Match", ifMatch);
        }
        if (token != null) {
            request.header(token.headerName(), token.token());
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    public String sessionCookie() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> "APPHUB_SESSION".equals(cookie.getName()))
                .findFirst().orElseThrow().getValue();
    }

    public JsonNode tree(HttpResponse<String> response) throws Exception {
        return json.readTree(response.body());
    }

    public JsonNode treeBytes(HttpResponse<byte[]> response) throws Exception {
        return json.readTree(response.body());
    }

    /** Asserts a Problem Details rejection and returns its body for further inspection. */
    public JsonNode problem(HttpResponse<String> response, int status, String code, String... forbidden) throws Exception {
        return problem(response.statusCode(), response.headers(), response.body(), status, code, forbidden);
    }

    /** Asserts a Problem Details rejection on a raw-byte response (icon endpoints). */
    public JsonNode problemBytes(HttpResponse<byte[]> response, int status, String code, String... forbidden)
            throws Exception {
        return problem(response.statusCode(), response.headers(),
                new String(response.body(), StandardCharsets.UTF_8), status, code, forbidden);
    }

    private JsonNode problem(int actualStatus, HttpHeaders headers, String body, int status, String code,
                             String... forbidden) throws Exception {
        assertThat(actualStatus).as(body).isEqualTo(status);
        assertThat(headers.firstValue("Content-Type").orElseThrow())
                .startsWith("application/problem+json");
        JsonNode parsed = json.readTree(body);
        assertThat(parsed.path("status").asInt()).isEqualTo(status);
        assertThat(parsed.path("code").asText()).isEqualTo(code);
        assertThat(parsed.path("traceId").asText())
                .isEqualTo(headers.firstValue("X-Trace-Id").orElseThrow());
        assertThat(body).doesNotContain("password_hash", "$2a$", "java.lang.", "SELECT ", "database-test-");
        if (forbidden.length > 0) {
            assertThat(body).doesNotContain(forbidden);
        }
        return parsed;
    }

    @Override
    public void close() {
        client.close();
    }
}
