package dev.apphub.api.ai;

import com.sun.net.httpserver.HttpServer;
import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Quota and timeout enforcement over real HTTP with a local upstream stub: exceeding the per-user or
 * per-project window yields 429 without an upstream call, a rejecting upstream yields 503 and a slow one
 * 504 with no fabricated text, each upstream failure is audited with its sanitized code, and quota
 * rejections leave the audit trail untouched.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AiQuotaAndTimeoutHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final String STUB_TEXT = "来自测试上游的建议：建议查看日志。";
    private static final List<String> UPSTREAM_REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpServer STUB = startStub();
    private static final int STUB_PORT = STUB.getAddress().getPort();

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_ai_quota_test")
            .withUsername("apphub_ai_quota")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void wiring(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("apphub.logs.cursor-key", () -> Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        properties.add("apphub.ai.api-key", () -> "stub-secret-key");
        properties.add("apphub.ai.base-url", () -> "http://127.0.0.1:" + STUB_PORT);
        properties.add("apphub.ai.model", () -> "gemini-test");
        properties.add("apphub.ai.timeout-seconds", () -> "1");
        properties.add("apphub.ai.user-quota.max-requests", () -> "3");
        properties.add("apphub.ai.project-quota.max-requests", () -> "6");
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    private final List<HttpBrowser> browsers = new ArrayList<>();

    @AfterEach
    void closeBrowsers() {
        browsers.forEach(HttpBrowser::close);
        browsers.clear();
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
    }

    @Test
    @Order(1)
    void aRejectingUpstreamBecomesASanitized503AndIsAuditedAsFailure() throws Exception {
        prepareFixture();
        HttpBrowser carol = login("carol", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        HttpResponse<String> response = carol.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "FAIL500 请解释这次失败"),
                carol.csrf());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
        JsonNode problem = json.readTree(response.body());
        assertThat(problem.path("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
        // No fabricated advice: a failed provider never yields an Explanation-shaped body.
        assertThat(problem.has("text")).isFalse();
        assertThat(response.body()).doesNotContain("stub-secret-key");
        assertThat(UPSTREAM_REQUESTS).hasSize(1);

        Long failures = jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_events WHERE action = 'AI_EXPLAIN' AND outcome = 'FAILURE'
                    AND trace_id = ?
                """, Long.class, problem.path("traceId").asText());
        assertThat(failures).isEqualTo(1L);
        String details = jdbc.queryForObject("""
                SELECT details FROM audit_events WHERE action = 'AI_EXPLAIN' AND trace_id = ?
                """, String.class, problem.path("traceId").asText());
        assertThat(details).contains("upstream=SERVICE_UNAVAILABLE");
    }

    @Test
    @Order(2)
    void aSlowUpstreamBecomesA504WithinTheConfiguredBound() throws Exception {
        HttpBrowser carol = login("carol", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        long startedAt = System.nanoTime();
        HttpResponse<String> response = carol.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "SLOWUPSTREAM 这次为什么慢"),
                carol.csrf());
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;

        assertThat(response.statusCode()).as(response.body()).isEqualTo(504);
        JsonNode problem = json.readTree(response.body());
        assertThat(problem.path("code").asText()).isEqualTo("UPSTREAM_TIMEOUT");
        // The configured one-second bound ended the wait; the stub needed two and a half.
        assertThat(elapsedMillis).isLessThan(2_500);

        String details = jdbc.queryForObject("""
                SELECT details FROM audit_events WHERE action = 'AI_EXPLAIN' AND trace_id = ?
                """, String.class, problem.path("traceId").asText());
        assertThat(details).contains("upstream=UPSTREAM_TIMEOUT");
    }

    @Test
    @Order(3)
    void theUserQuotaRefusesTheFourthRequestWithoutReachingTheUpstream() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        for (int attempt = 1; attempt <= 3; attempt++) {
            HttpResponse<String> allowed = alice.json("POST", "/api/v1/ai/explanations",
                    Map.of("projectId", Long.toString(sharedProject()), "prompt", "第 " + attempt + " 个问题"),
                    alice.csrf());
            assertThat(allowed.statusCode()).as(allowed.body()).isEqualTo(200);
        }
        assertThat(UPSTREAM_REQUESTS).hasSize(3);

        HttpResponse<String> refused = alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "第 4 个问题"), alice.csrf());
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(429);
        JsonNode problem = json.readTree(refused.body());
        assertThat(problem.path("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(problem.path("detail").asText()).contains("user");
        // The refused call never reached the upstream.
        assertThat(UPSTREAM_REQUESTS).hasSize(3);

        // The rejection left no audit record: quotas guard, they are not explanations.
        Long audited = jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_events WHERE action = 'AI_EXPLAIN' AND trace_id = ?
                """, Long.class, problem.path("traceId").asText());
        assertThat(audited).isZero();
    }

    @Test
    @Order(4)
    void theProjectQuotaRefusesAcrossUsersWithoutReachingTheUpstream() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        // Two earlier requests came from carol, three from alice; the sixth per-project slot is bob's.
        HttpResponse<String> allowed = bob.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "bob 的第一个问题"), bob.csrf());
        assertThat(allowed.statusCode()).as(allowed.body()).isEqualTo(200);

        HttpResponse<String> refused = bob.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "bob 的第二个问题"), bob.csrf());
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(429);
        JsonNode problem = json.readTree(refused.body());
        assertThat(problem.path("code").asText()).isEqualTo("RATE_LIMITED");
        // bob's own user quota was not exhausted; the project dimension refused.
        assertThat(problem.path("detail").asText()).contains("project");
        assertThat(UPSTREAM_REQUESTS).hasSize(1);
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        createUser(admin, "carol", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('AI quota root', '/tmp/apphub-ai-quota-root', SHA2('/tmp/apphub-ai-quota-root', 256), ?)
                """, userId("admin"));
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem)
                VALUES (?, 'AI quota project', 'ai-quota-project', SHA2('ai-quota-project', 256), 'NODE')
                """, sharedRoot());
        for (String username : List.of("alice", "bob", "carol")) {
            jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'VIEWER')",
                    sharedProject(), userId(username));
        }
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'AI quota project'", Long.class);
    }

    private long sharedRoot() {
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'AI quota root'", Long.class);
    }

    private long userId(String username) {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = ?", Long.class, username);
    }

    private void createUser(HttpBrowser admin, String username, String role) throws Exception {
        HttpResponse<String> response = admin.json("POST", "/api/v1/admin/users",
                Map.of("username", username, "password", USER_PASSWORD, "displayName", username,
                        "globalRole", role), admin.csrf());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    }

    private HttpBrowser browser() {
        HttpBrowser browser = new HttpBrowser(port, json);
        browsers.add(browser);
        return browser;
    }

    private HttpBrowser admin() throws Exception {
        return login("admin", ADMIN_PASSWORD);
    }

    private HttpBrowser login(String username, String password) throws Exception {
        HttpBrowser browser = browser();
        assertThat(browser.login(username, password).statusCode()).isEqualTo(200);
        return browser;
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            // A slow request must not serialize behind the executor: each request is handled independently
            // so the configured client-side timeout is decided by the request under test alone.
            server.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "ai-quota-stub");
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/", exchange -> {
                try {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    UPSTREAM_REQUESTS.add(body);
                    if (body.contains("SLOWUPSTREAM")) {
                        Thread.sleep(2_500);
                    }
                    if (body.contains("FAIL500")) {
                        byte[] failure = "{\"error\":{\"message\":\"stub rejection\"}}".getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(500, failure.length);
                        exchange.getResponseBody().write(failure);
                        return;
                    }
                    byte[] bytes = ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\""
                            + STUB_TEXT + "\"}]}}]}").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.start();
            return server;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to start the upstream stub", failure);
        }
    }
}
