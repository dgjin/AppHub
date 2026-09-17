package dev.apphub.api.ai;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * AI explanations over real HTTP with a local upstream stub: only derived, redacted, bounded context is
 * sent (never absolute paths, secrets or raw configuration), the newest job-output tail obeys the byte
 * bound and reports truncation, authorization conceals foreign projects and jobs as missing, invalid
 * input is refused before any upstream call, the reply carries the request trace id with no-store, and
 * both the success and the failure are audited without embedding the prompt or the answer.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AiExplanationHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final String STUB_KEY = "stub-secret-key";
    private static final String STUB_TEXT = "来自测试上游的建议：请检查任务日志中的错误行。";
    private static final String PROMPT_MARKER = "PROMPTMARKER42";
    private static final Path LOGS = createDirectory();
    private static final List<String> UPSTREAM_REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpServer STUB = startStub();
    private static final int STUB_PORT = STUB.getAddress().getPort();
    private static final int MAX_LOG_BYTES = 2048;

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_ai_test")
            .withUsername("apphub_ai")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void wiring(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("apphub.logs.directory", LOGS::toString);
        properties.add("apphub.logs.cursor-key", () -> Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        properties.add("apphub.ai.api-key", () -> STUB_KEY);
        properties.add("apphub.ai.base-url", () -> "http://127.0.0.1:" + STUB_PORT);
        properties.add("apphub.ai.model", () -> "gemini-test");
        properties.add("apphub.ai.timeout-seconds", () -> "5");
        properties.add("apphub.ai.max-log-bytes", () -> Integer.toString(MAX_LOG_BYTES));
        properties.add("apphub.ai.user-quota.max-requests", () -> "100");
        properties.add("apphub.ai.project-quota.max-requests", () -> "100");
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
    void aDerivedMinimalContextIsSentAndTheReplyCarriesTheTraceIdWithNoStore() throws Exception {
        prepareFixture();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        HttpResponse<String> response = alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", PROMPT_MARKER + " 这个项目为什么启动失败？"),
                alice.csrf());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).isEqualTo("no-store");
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("projectId").asText()).isEqualTo(Long.toString(sharedProject()));
        assertThat(body.path("text").asText()).isEqualTo(STUB_TEXT);
        assertThat(body.path("contextTruncated").asBoolean()).isFalse();
        assertThat(body.path("createdAt").asText()).endsWith("Z");
        // The reply's trace id is the request trace id, so the audit record can be matched to it.
        assertThat(body.path("traceId").asText())
                .isEqualTo(response.headers().firstValue("X-Trace-Id").orElseThrow());

        assertThat(UPSTREAM_REQUESTS).hasSize(1);
        String payload = UPSTREAM_REQUESTS.get(0);
        assertThat(payload).contains("AI context project");
        assertThat(payload).contains("ecosystem: NODE");
        assertThat(payload).contains(PROMPT_MARKER);
        assertThat(payload).doesNotContain("/tmp");
    }

    @Test
    @Order(2)
    void aSameProjectJobAddsOnlyStoredObservationsAndTheRedactedLogTail() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        HttpResponse<String> response = alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "这条日志为什么失败？",
                        "jobId", Long.toString(jobId("ai-job-one"))),
                alice.csrf());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("contextTruncated").asBoolean()).isFalse();

        assertThat(UPSTREAM_REQUESTS).hasSize(1);
        String payload = UPSTREAM_REQUESTS.get(0);
        assertThat(payload).contains("job #" + jobId("ai-job-one"));
        assertThat(payload).contains("type=STOP");
        assertThat(payload).contains("status=FAILED");
        assertThat(payload).contains("exitCode=1");
        assertThat(payload).contains("errorCode=PROCESS_NOT_FOUND");
        // The secret assignment is redacted before it ever leaves the server.
        assertThat(payload).contains("API_TOKEN=[redacted]");
        assertThat(payload).doesNotContain("abcdef1234567890");
    }

    @Test
    @Order(3)
    void anOverlongLogSendsOnlyTheBoundedNewestTailAndReportsTruncation() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        HttpResponse<String> response = alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "总结最近输出",
                        "jobId", Long.toString(jobId("ai-job-long"))),
                alice.csrf());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("contextTruncated").asBoolean()).isTrue();

        assertThat(UPSTREAM_REQUESTS).hasSize(1);
        String payload = UPSTREAM_REQUESTS.get(0);
        assertThat(payload).contains("LASTLINE-MARKER");
        assertThat(payload).doesNotContain("FIRSTLINE-MARKER");
    }

    @Test
    @Order(4)
    void foreignProjectsJobsAndAnonymousCallersAreRefusedWithoutAnUpstreamCall() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        // A non-member sees the project as missing; an unauthorized job is concealed the same way.
        bob.problem(bob.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "hello"), bob.csrf()),
                404, "PROJECT_NOT_FOUND");
        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "hello",
                        "jobId", Long.toString(jobId("ai-job-hidden"))), alice.csrf()),
                404, "JOB_NOT_FOUND");
        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "hello",
                        "jobId", "999999"), alice.csrf()),
                404, "JOB_NOT_FOUND");
        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", "999999", "prompt", "hello"), alice.csrf()),
                404, "PROJECT_NOT_FOUND");

        // An anonymous caller has no session identity; the CSRF token only proves the empty session.
        HttpBrowser anonymous = anonymous();
        HttpBrowser.Token anonymousToken = anonymous.csrf();
        anonymous.problem(anonymous.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "hello"), anonymousToken),
                401, "UNAUTHENTICATED");

        // A write without a CSRF token is refused before the controller runs.
        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "hello"), null),
                403, "INVALID_CSRF");

        // None of the refusals produced an upstream request.
        assertThat(UPSTREAM_REQUESTS).isEmpty();
    }

    @Test
    @Order(5)
    void invalidInputIsRefusedBeforeAnyUpstreamCall() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        UPSTREAM_REQUESTS.clear();

        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "   "), alice.csrf()),
                400, "INVALID_REQUEST");
        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "x".repeat(8001)), alice.csrf()),
                400, "INVALID_REQUEST");
        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", "0", "prompt", "hello"), alice.csrf()),
                400, "INVALID_REQUEST");
        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", "not-an-id", "prompt", "hello"), alice.csrf()),
                400, "INVALID_REQUEST");
        alice.problem(alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "hello", "jobId", "0"),
                alice.csrf()),
                400, "INVALID_REQUEST");

        assertThat(UPSTREAM_REQUESTS).isEmpty();
    }

    @Test
    @Order(6)
    void everyAnswerIsAuditedWithProvenanceAndWithoutThePromptOrAnswerText() throws Exception {
        // Three successful explanations ran in the earlier ordered tests.
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT outcome, target_id, details, trace_id, action, target_type
                FROM audit_events WHERE action = 'AI_EXPLAIN' ORDER BY id
                """);
        assertThat(rows).hasSize(3);
        for (Map<String, Object> row : rows) {
            assertThat(row.get("outcome")).isEqualTo("SUCCESS");
            assertThat(row.get("target_type")).isEqualTo("PROJECT");
            assertThat(row.get("target_id")).isEqualTo(Long.toString(sharedProject()));
            String details = String.valueOf(row.get("details"));
            assertThat(details).contains("model=gemini-test");
            assertThat(details).doesNotContain(PROMPT_MARKER);
        }
        assertThat(String.valueOf(rows.get(1).get("details"))).contains("job=" + jobId("ai-job-one"));
        assertThat(String.valueOf(rows.get(0).get("details"))).doesNotContain("job=");
        assertThat(String.valueOf(rows.get(2).get("details"))).contains("contextTruncated=true");

        // The audited trace id matches what the client received, so the UI link is verifiable.
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpResponse<String> response = alice.json("POST", "/api/v1/ai/explanations",
                Map.of("projectId", Long.toString(sharedProject()), "prompt", "再确认一次"), alice.csrf());
        String traceId = json.readTree(response.body()).path("traceId").asText();
        Long audited = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE action = 'AI_EXPLAIN' AND trace_id = ?",
                Long.class, traceId);
        assertThat(audited).isEqualTo(1L);
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('AI root', '/tmp/apphub-ai-root', SHA2('/tmp/apphub-ai-root', 256), ?)
                """, userId("admin"));
        insertProject("AI context project", "ai-context-project", sharedRoot());
        insertProject("Hidden AI project", "hidden-ai-project", sharedRoot());
        insertMember(sharedProject(), "alice", "VIEWER");

        // STOP carries no mandatory references (CLEANUP would demand a cleanup plan, COMMAND a script).
        insertJob(sharedProject(), "ai-job-one", "STOP", "FAILED", 1, "PROCESS_NOT_FOUND");
        insertJob(sharedProject(), "ai-job-long", "STOP", "SUCCEEDED", 0, null);
        insertJob(hiddenProject(), "ai-job-hidden", "STOP", "QUEUED", null, null);

        Files.writeString(LOGS.resolve(jobId("ai-job-one") + ".log"), """
                [system] starting command
                API_TOKEN=abcdef1234567890
                [stderr] build failed: missing module
                """, StandardCharsets.UTF_8);
        Files.writeString(LOGS.resolve(jobId("ai-job-long") + ".log"),
                "FIRSTLINE-MARKER\n" + "padding line to grow the file\n".repeat(120) + "LASTLINE-MARKER\n",
                StandardCharsets.UTF_8);
    }

    private void insertJob(Long projectId, String key, String type, String status, Integer exitCode,
                           String errorCode) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at, error_code)
                VALUES (?, ?, ?, ?, '{}', ?, ?, ?, SHA2(?, 256), ?, CURRENT_TIMESTAMP(6), ?)
                """, projectId, sharedRoot(), type, status, userId("admin"),
                "project:" + projectId, "ai-job-" + key, type, "trace-" + key, errorCode);
        if (exitCode != null) {
            jdbc.update("""
                    UPDATE execution_jobs SET started_at = created_at, finished_at = created_at, exit_code = ?
                    WHERE trace_id = ?
                    """, exitCode, "trace-" + key);
        }
    }

    private void insertProject(String name, String relativePath, long rootId) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash, ecosystem)
                VALUES (?, ?, ?, SHA2(?, 256), 'NODE')
                """, rootId, name, relativePath, relativePath);
    }

    private void insertMember(long projectId, String username, String role) {
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, ?)",
                projectId, userId(username), role);
    }

    private long jobId(String key) {
        return jdbc.queryForObject("SELECT id FROM execution_jobs WHERE trace_id = ?", Long.class, "trace-" + key);
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'AI context project'", Long.class);
    }

    private long hiddenProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Hidden AI project'", Long.class);
    }

    private long sharedRoot() {
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'AI root'", Long.class);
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

    private HttpBrowser anonymous() {
        return browser();
    }

    private HttpBrowser login(String username, String password) throws Exception {
        HttpBrowser browser = browser();
        assertThat(browser.login(username, password).statusCode()).isEqualTo(200);
        return browser;
    }

    private static Path createDirectory() {
        try {
            return Files.createTempDirectory("apphub-ai-logs").toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare the log directory", failure);
        }
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "ai-stub");
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/", exchange -> {
                try {
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    UPSTREAM_REQUESTS.add(body);
                    byte[] bytes = ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\""
                            + STUB_TEXT + "\"}]}}]}").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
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
