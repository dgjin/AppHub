package dev.apphub.api.project;

import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * Exercises the P2 controlled-root registry and root scan over real HTTP against real MySQL, including
 * authorization, CSRF, idempotent replay and persistence across an application restart.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ProjectRootsHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path APPROVED_BASE = createApprovedBase();

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_roots_test")
            .withUsername("apphub_roots")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("apphub.roots.allowed-bases", APPROVED_BASE::toString);
    }

    private static Path createApprovedBase() {
        try {
            Path base = Files.createTempDirectory("apphub-approved-roots");
            Files.createDirectories(base.resolve("project-a/nested"));
            Files.createDirectories(base.resolve("project-b"));
            return base;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare an approved root base", failure);
        }
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired RootProperties rootProperties;
    private final List<HttpBrowser> browsers = new ArrayList<>();

    @AfterEach
    void closeBrowsers() {
        browsers.forEach(HttpBrowser::close);
        browsers.clear();
    }

    @Test
    @Order(1)
    void anonymousAndOrdinaryUsersCannotReachTheRootRegistry() throws Exception {
        HttpBrowser anonymous = browser();
        anonymous.problem(anonymous.get("/api/v1/roots"), 401, "UNAUTHENTICATED");
        // CSRF is enforced before authorization, so an anonymous write is refused for the missing token.
        anonymous.problem(anonymous.send("POST", "/api/v1/roots", "application/json",
                "{\"name\":\"n\",\"path\":\"/\"}", null), 403, "INVALID_CSRF");

        HttpBrowser admin = admin();
        createUser(admin, "ordinary-user", USER_PASSWORD, "USER");
        HttpBrowser ordinary = login("ordinary-user", USER_PASSWORD);
        ordinary.problem(ordinary.get("/api/v1/roots"), 403, "FORBIDDEN");
        ordinary.problem(ordinary.json("POST", "/api/v1/roots",
                Map.of("name", "n", "path", APPROVED_BASE.toString()), ordinary.csrf()), 403, "FORBIDDEN");
    }

    @Test
    @Order(2)
    void writesRequireAValidCsrfToken() throws Exception {
        HttpBrowser admin = admin();
        admin.problem(admin.json("POST", "/api/v1/roots",
                Map.of("name", "no-csrf", "path", APPROVED_BASE.toString()), null), 403, "INVALID_CSRF");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_roots", Integer.class)).isZero();
    }

    @Test
    @Order(3)
    void onlyApprovedNonOverlappingDirectoriesCanBeRegistered() throws Exception {
        assertThat(rootProperties.allowedBases()).containsExactly(APPROVED_BASE.toString());
        HttpBrowser admin = admin();
        HttpBrowser.Token token = admin.csrf();
        admin.problem(admin.json("POST", "/api/v1/roots", Map.of("name", "outside", "path", "/"), token),
                403, "ROOT_NOT_APPROVED");
        admin.problem(admin.json("POST", "/api/v1/roots",
                Map.of("name", "relative", "path", "relative/dir"), token), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", "/api/v1/roots",
                Map.of("name", "missing", "path", APPROVED_BASE.resolve("absent").toString()), token),
                400, "INVALID_REQUEST");

        Path first = APPROVED_BASE.resolve("project-a");
        HttpResponse<String> created = admin.json("POST", "/api/v1/roots",
                Map.of("name", "First root", "path", first.toString()), token);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode root = admin.tree(created);
        assertThat(root.path("canonicalPath").asText()).isEqualTo(first.toRealPath().toString());
        assertThat(root.path("enabled").asBoolean()).isTrue();
        assertThat(root.path("version").asLong()).isZero();
        assertThat(root.path("id").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(created.headers().firstValue("Location").orElseThrow())
                .endsWith("/api/v1/roots/" + root.path("id").asText());
        assertThat(jdbc.queryForObject("SELECT path_hash FROM project_roots WHERE id = ?", String.class,
                Long.parseLong(root.path("id").asText())))
                .isEqualTo(sha256(first.toRealPath().toString()));

        // A repeat of the same directory, its parent and one of its subdirectories are all refused.
        admin.problem(admin.json("POST", "/api/v1/roots",
                Map.of("name", "duplicate", "path", first.toString()), token), 409, "ROOT_OVERLAP");
        admin.problem(admin.json("POST", "/api/v1/roots",
                Map.of("name", "parent", "path", APPROVED_BASE.toString()), token), 409, "ROOT_OVERLAP");
        admin.problem(admin.json("POST", "/api/v1/roots",
                Map.of("name", "child", "path", first.resolve("nested").toString()), token), 409, "ROOT_OVERLAP");

        HttpResponse<String> page = admin.get("/api/v1/roots?page=0&size=10");
        assertThat(page.statusCode()).isEqualTo(200);
        JsonNode body = admin.tree(page);
        assertThat(body.path("page").asInt()).isZero();
        assertThat(body.path("size").asInt()).isEqualTo(10);
        assertThat(body.path("total").asLong()).isEqualTo(1);
        assertThat(body.path("items")).hasSize(1);
        assertThat(body.path("items").get(0).path("name").asText()).isEqualTo("First root");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'ROOT_CREATE'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    @Order(4)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void scansAreIdempotentPerKeyAndOnlyQueueWork() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser.Token token = admin.csrf();
        long rootId = createdRootId();
        String path = "/api/v1/roots/" + rootId + "/scans";

        admin.problem(admin.send("POST", path, null, "", token), 400, "INVALID_REQUEST");
        admin.problem(admin.send("POST", path, null, "", token, "not a key", null), 400, "INVALID_REQUEST");
        admin.problem(admin.send("POST", "/api/v1/roots/9999/scans", null, "", token, "scan-key-1", null),
                404, "ROOT_NOT_FOUND");

        HttpResponse<String> accepted = admin.send("POST", path, null, "", token, "scan-key-1", null);
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        JsonNode task = admin.tree(accepted);
        assertThat(task.path("status").asText()).isEqualTo("QUEUED");
        String jobId = task.path("jobId").asText();
        assertThat(jobId).matches("[1-9][0-9]{0,18}");

        Map<String, Object> stored = jdbc.queryForMap("SELECT * FROM execution_jobs WHERE id = ?", Long.parseLong(jobId));
        assertThat(stored.get("type")).isEqualTo("SCAN");
        assertThat(stored.get("project_id")).isNull();
        assertThat(((Number) stored.get("root_id")).longValue()).isEqualTo(rootId);
        assertThat(stored.get("idempotency_scope")).isEqualTo("root:" + rootId);
        assertThat(stored.get("status")).isEqualTo("QUEUED");

        // Replaying the same key returns the original job instead of queueing a second scan.
        HttpResponse<String> replay = admin.send("POST", path, null, "", token, "scan-key-1", null);
        assertThat(replay.statusCode()).isEqualTo(202);
        assertThat(admin.tree(replay).path("jobId").asText()).isEqualTo(jobId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs", Integer.class)).isEqualTo(1);

        HttpResponse<String> second = admin.send("POST", path, null, "", token, "scan-key-2", null);
        assertThat(second.statusCode()).isEqualTo(202);
        assertThat(admin.tree(second).path("jobId").asText()).isNotEqualTo(jobId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs", Integer.class)).isEqualTo(2);

        // Queueing a scan neither executes anything nor auto-approves discovered commands.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM script_versions", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_scripts", Integer.class)).isZero();
    }

    @Test
    @Order(5)
    void registryAndQueuedScansSurviveAnApplicationRestart() throws Exception {
        // This method runs against a context rebuilt after @DirtiesContext closed the previous one.
        HttpBrowser admin = admin();
        HttpResponse<String> page = admin.get("/api/v1/roots?size=10");
        assertThat(page.statusCode()).isEqualTo(200);
        JsonNode roots = admin.tree(page);
        assertThat(roots.path("total").asLong()).isEqualTo(1);
        assertThat(roots.path("items").get(0).path("canonicalPath").asText())
                .isEqualTo(APPROVED_BASE.resolve("project-a").toRealPath().toString());

        // P2 exposes no job query endpoint (that arrives with the runner phase), so the queued work is
        // verified directly in storage rather than through an API this stage does not provide.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'SCAN'", Integer.class))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_users WHERE username = 'admin'", Integer.class))
                .isEqualTo(1);
    }

    private long createdRootId() {
        return jdbc.queryForObject("SELECT id FROM project_roots ORDER BY id", Long.class);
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

    private void createUser(HttpBrowser admin, String username, String password, String role) throws Exception {
        HttpResponse<String> response = admin.json("POST", "/api/v1/admin/users",
                Map.of("username", username, "password", password, "displayName", "HTTP test user",
                        "globalRole", role), admin.csrf());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    }

    private static String sha256(String canonicalPath) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonicalPath.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
