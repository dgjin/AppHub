package dev.apphub.api.execution;

import dev.apphub.apitest.HttpBrowser;
import dev.apphub.core.execution.JobLogStore;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
 * Job log paging over real HTTP: project authorization per chunk, a signed cursor bound to one job and
 * expiring, redaction before the byte limit, and storage on disk rather than in the database.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JobLogHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path LOGS = createDirectory();
    private static final byte[] CURSOR_KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final String CURSOR_KEY_BASE64 = Base64.getEncoder().encodeToString(CURSOR_KEY);

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_log_test")
            .withUsername("apphub_log")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("apphub.logs.directory", LOGS::toString);
        properties.add("apphub.logs.cursor-key", () -> CURSOR_KEY_BASE64);
    }

    private static Path createDirectory() {
        try {
            return Files.createTempDirectory("apphub-job-logs").toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare the log directory", failure);
        }
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JobLogStore store;
    private final List<HttpBrowser> browsers = new ArrayList<>();

    @AfterEach
    void closeBrowsers() {
        browsers.forEach(HttpBrowser::close);
        browsers.clear();
    }

    @Test
    @Order(1)
    void outputIsAuthorizedPerChunkAndStoredOutsideTheDatabase() throws Exception {
        HttpBrowser admin = admin();
        prepareFixtures(admin);
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long jobId = insertJob("STOP", sharedProject());
        long scanJobId = insertJob("SCAN", null);

        StringBuilder story = new StringBuilder();
        for (int line = 0; line < 2_000; line++) {
            story.append("line ").append(line).append(" of the build output\n");
        }
        store.append(jobId, story.toString());

        bob.problem(bob.get("/api/v1/jobs/" + jobId + "/logs"), 404, "PROJECT_NOT_FOUND");
        anonymous().problem(anonymous().get("/api/v1/jobs/" + jobId + "/logs"), 401, "UNAUTHENTICATED");
        bob.problem(bob.get("/api/v1/jobs/999999/logs"), 404, "JOB_NOT_FOUND");
        alice.problem(alice.get("/api/v1/jobs/" + jobId + "/logs?limitBytes=65537"), 400, "INVALID_REQUEST");

        // Paging returns bounded chunks that together reproduce the redacted stream exactly.
        StringBuilder reassembled = new StringBuilder();
        String cursor = null;
        int chunks = 0;
        boolean eof = false;
        while (!eof && chunks < 20) {
            String path = "/api/v1/jobs/" + jobId + "/logs?limitBytes=16384"
                    + (cursor == null ? "" : "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8));
            HttpResponse<String> response = alice.get(path);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            JsonNode chunk = alice.tree(response);
            assertThat(chunk.path("returnedBytes").asInt()).isLessThanOrEqualTo(16_384);
            assertThat(chunk.path("returnedBytes").asInt())
                    .isEqualTo(chunk.path("text").asText().getBytes(StandardCharsets.UTF_8).length);
            reassembled.append(chunk.path("text").asText());
            eof = chunk.path("eof").asBoolean();
            cursor = chunk.path("nextCursor").isNull() ? null : chunk.path("nextCursor").asText();
            chunks++;
        }
        assertThat(chunks).isGreaterThan(1);
        assertThat(reassembled.toString()).isEqualTo(story.toString());

        // The output is on disk, and no database row carries it.
        Path file = LOGS.resolve(jobId + ".log");
        assertThat(file).exists();
        assertThat(Files.size(file)).isEqualTo(story.toString().getBytes(StandardCharsets.UTF_8).length);
        assertThat(jdbc.queryForList("SELECT details FROM audit_events WHERE details IS NOT NULL", String.class))
                .noneMatch(details -> details.contains("line 1999 of the build output"));

        // A root scan has no project, so only an administrator may read its output.
        store.append(scanJobId, "scan output\n");
        alice.problem(alice.get("/api/v1/jobs/" + scanJobId + "/logs"), 403, "FORBIDDEN");
        assertThat(admin.get("/api/v1/jobs/" + scanJobId + "/logs").statusCode()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void cursorsAreSignedJobBoundAndExpiringAndOutputIsRedacted() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        long jobId = insertJob("STOP", sharedProject());
        store.append(jobId, "connecting\n");
        store.append(jobId, "API_TOKEN=abc123secret\npassword: hunter2\nBearer tok_live_987\n");
        store.append(jobId, "done\n");

        HttpResponse<String> chunk = alice.get("/api/v1/jobs/" + jobId + "/logs");
        assertThat(chunk.statusCode()).as(chunk.body()).isEqualTo(200);
        String text = alice.tree(chunk).path("text").asText();
        assertThat(text).contains("[redacted]", "connecting", "done")
                .doesNotContain("abc123secret", "hunter2", "tok_live_987");

        // A cursor from another job, a tampered cursor and an expired cursor are all refused.
        long otherJob = insertJob("STOP", sharedProject());
        store.append(otherJob, "other\n".repeat(6_000));
        String otherCursor = alice.tree(alice.get("/api/v1/jobs/" + otherJob + "/logs?limitBytes=1024"))
                .path("nextCursor").asText();
        alice.problem(alice.get("/api/v1/jobs/" + jobId + "/logs?cursor="
                + URLEncoder.encode(otherCursor, StandardCharsets.UTF_8)), 409, "CURSOR_EXPIRED");
        alice.problem(alice.get("/api/v1/jobs/" + jobId + "/logs?cursor="
                + URLEncoder.encode(tampered(jobId), StandardCharsets.UTF_8)), 409, "CURSOR_EXPIRED");
        alice.problem(alice.get("/api/v1/jobs/" + jobId + "/logs?cursor="
                + URLEncoder.encode(expired(jobId), StandardCharsets.UTF_8)), 409, "CURSOR_EXPIRED");
    }

    private String tampered(long jobId) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                (jobId + ":" + (System.currentTimeMillis() + 60_000) + ":0:deadbeef").getBytes(StandardCharsets.UTF_8));
    }

    private String expired(long jobId) {
        long past = System.currentTimeMillis() - 60_000;
        String payload = jobId + ":" + past + ":0";
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((payload + ":" + signature(payload)).getBytes(StandardCharsets.UTF_8));
    }

    private String signature(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(CURSOR_KEY, "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private long insertJob(String type, Long projectId) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, ?, ?, 'QUEUED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-log', CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), type, userId("admin"),
                projectId == null ? "root:" + rootId() : "project:" + projectId,
                "log-job-" + type + "-" + (projectId == null ? "scan" : projectId) + "-" + System.nanoTime(),
                type);
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private long rootId() {
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Log root'", Long.class);
    }

    private void prepareFixtures(HttpBrowser admin) throws Exception {
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Log root', '/tmp/apphub-log-root', SHA2('/tmp/apphub-log-root', 256), ?)
                """, userId("admin"));
        long rootId = rootId();
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, 'Log project', 'log-project', SHA2('log-project', 256))
                """, rootId);
        long shared = sharedProject();
        String version = "\"" + jdbc.queryForObject("SELECT version FROM projects WHERE id = ?", Long.class,
                shared) + "\"";
        assertThat(admin.json("PUT", "/api/v1/projects/" + shared + "/members",
                Map.of("userId", Long.toString(userId("alice")), "projectRole", "VIEWER", "capabilities", List.of()),
                admin.csrf(), version).statusCode()).isEqualTo(200);
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Log project'", Long.class);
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
}
