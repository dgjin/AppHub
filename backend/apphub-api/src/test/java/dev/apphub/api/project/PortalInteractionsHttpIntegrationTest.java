package dev.apphub.api.project;

import dev.apphub.apitest.HttpBrowser;
import java.net.http.HttpResponse;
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
 * Portal visits, likes and interaction aggregates over real HTTP and MySQL. Rows are appended only
 * for currently visible targets, counts are real, and invisible or archived projects never appear.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PortalInteractionsHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_interaction_test")
            .withUsername("apphub_interaction")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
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

    @Test
    @Order(1)
    void visitsAppendRealRowsForCurrentlyVisibleTargetsOnly() throws Exception {
        ensureUser("alice", "USER");
        ensureUser("bob", "USER");
        HttpBrowser admin = admin();
        long p1 = seedProject("Portal P1");
        grantMembership(admin, p1, "alice");
        long p2 = seedProject("Portal P2");
        grantMembership(admin, p2, "bob");
        long p3 = seedProject("Portal P3");
        grantMembership(admin, p3, "alice");
        archiveProject(admin, p3);

        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);

        // Anonymous writes are CSRF-gated before authentication is even considered.
        HttpBrowser anon = anonymous();
        anon.problem(anon.send("POST", "/api/v1/portal/visits/projects/" + p1, null, "", null),
                403, "INVALID_CSRF");
        anon.problem(anon.send("POST", "/api/v1/portal/visits/projects/" + p1, null, "", anon.csrf()),
                401, "UNAUTHENTICATED");

        // Hidden, archived and missing targets are indistinguishable from each other.
        bob.problem(bob.json("POST", "/api/v1/portal/visits/projects/" + p1, null, bob.csrf()),
                404, "PROJECT_NOT_FOUND");
        alice.problem(alice.json("POST", "/api/v1/portal/visits/projects/" + p3, null, alice.csrf()),
                404, "PROJECT_NOT_FOUND");
        alice.problem(alice.json("POST", "/api/v1/portal/visits/projects/999999", null, alice.csrf()),
                404, "PROJECT_NOT_FOUND");
        alice.problem(alice.json("POST", "/api/v1/portal/visits/custom-apps/999999", null, alice.csrf()),
                404, "CUSTOM_APP_NOT_FOUND");
        alice.problem(alice.json("POST", "/api/v1/portal/visits/projects/0", null, alice.csrf()),
                400, "INVALID_REQUEST");

        // Each real open appends one row; repeated opens are never deduplicated.
        assertThat(alice.json("POST", "/api/v1/portal/visits/projects/" + p1, null, alice.csrf()).statusCode())
                .isEqualTo(204);
        assertThat(alice.json("POST", "/api/v1/portal/visits/projects/" + p1, null, alice.csrf()).statusCode())
                .isEqualTo(204);
        assertThat(bob.json("POST", "/api/v1/portal/visits/projects/" + p2, null, bob.csrf()).statusCode())
                .isEqualTo(204);
        long c1 = createApp(admin, "Toolbox", "https://toolbox.example.com/");
        assertThat(alice.json("POST", "/api/v1/portal/visits/custom-apps/" + c1, null, alice.csrf()).statusCode())
                .isEqualTo(204);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_visits WHERE project_id = ? AND user_id = ?",
                Integer.class, p1, userId("alice"))).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_visits WHERE custom_app_id = ? "
                + "AND user_id = ?", Integer.class, c1, userId("alice"))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_visits WHERE project_id = ? "
                + "AND user_id <> ?", Integer.class, p1, userId("alice"))).isZero();
    }

    @Test
    @Order(2)
    void likesAreIdempotentAssignmentsWithRealSharedCounters() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long p1 = projectId("Portal P1");
        long p3 = projectId("Portal P3");
        long c1 = appId("Toolbox");

        // Invisible and archived targets are 404; a missing body field is a client error.
        bob.problem(bob.json("PUT", "/api/v1/portal/likes/projects/" + p1, Map.of("liked", true), bob.csrf()),
                404, "PROJECT_NOT_FOUND");
        alice.problem(alice.json("PUT", "/api/v1/portal/likes/projects/" + p3, Map.of("liked", true), alice.csrf()),
                404, "PROJECT_NOT_FOUND");
        alice.problem(alice.json("PUT", "/api/v1/portal/likes/projects/" + p1, Map.of(), alice.csrf()),
                400, "INVALID_REQUEST");

        // One like per user and target, no matter how often it is assigned.
        HttpResponse<String> liked = alice.json("PUT", "/api/v1/portal/likes/projects/" + p1,
                Map.of("liked", true), alice.csrf());
        assertThat(liked.statusCode()).as(liked.body()).isEqualTo(200);
        JsonNode state = alice.tree(liked);
        assertThat(state.path("targetKind").asText()).isEqualTo("PROJECT");
        assertThat(state.path("targetId").asText()).isEqualTo(Long.toString(p1));
        assertThat(state.path("likeCount").asLong()).isEqualTo(1);
        assertThat(state.path("likedByMe").asBoolean()).isTrue();
        JsonNode repeated = alice.tree(alice.json("PUT", "/api/v1/portal/likes/projects/" + p1,
                Map.of("liked", true), alice.csrf()));
        assertThat(repeated.path("likeCount").asLong()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_likes WHERE project_id = ?",
                Integer.class, p1)).isEqualTo(1);

        // A second user raises the shared counter; unliking removes exactly the caller's row.
        JsonNode adminLiked = admin.tree(admin.json("PUT", "/api/v1/portal/likes/projects/" + p1,
                Map.of("liked", true), admin.csrf()));
        assertThat(adminLiked.path("likeCount").asLong()).isEqualTo(2);
        JsonNode unliked = alice.tree(alice.json("PUT", "/api/v1/portal/likes/projects/" + p1,
                Map.of("liked", false), alice.csrf()));
        assertThat(unliked.path("likeCount").asLong()).isEqualTo(1);
        assertThat(unliked.path("likedByMe").asBoolean()).isFalse();
        JsonNode unlikedAgain = alice.tree(alice.json("PUT", "/api/v1/portal/likes/projects/" + p1,
                Map.of("liked", false), alice.csrf()));
        assertThat(unlikedAgain.path("likeCount").asLong()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_likes WHERE project_id = ? AND user_id = ?",
                Integer.class, p1, userId("alice"))).isZero();

        // Custom app likes follow the same rules for every enabled account.
        alice.problem(alice.json("PUT", "/api/v1/portal/likes/custom-apps/999999", Map.of("liked", true),
                alice.csrf()), 404, "CUSTOM_APP_NOT_FOUND");
        assertThat(alice.tree(alice.json("PUT", "/api/v1/portal/likes/custom-apps/" + c1, Map.of("liked", true),
                alice.csrf())).path("likeCount").asLong()).isEqualTo(1);
        JsonNode bothLiked = bob.tree(bob.json("PUT", "/api/v1/portal/likes/custom-apps/" + c1,
                Map.of("liked", true), bob.csrf()));
        assertThat(bothLiked.path("targetKind").asText()).isEqualTo("CUSTOM_APP");
        assertThat(bothLiked.path("likeCount").asLong()).isEqualTo(2);
        assertThat(bothLiked.path("likedByMe").asBoolean()).isTrue();
    }

    @Test
    @Order(3)
    void interactionsAggregateVisibleTargetsWithCallerScopedState() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long p1 = projectId("Portal P1");
        long p2 = projectId("Portal P2");
        long p3 = projectId("Portal P3");
        long c1 = appId("Toolbox");
        long c2 = createApp(admin, "Idle Board", "https://idle.example.com/");

        // One more real open by a second user separates shared totals from personal counts.
        assertThat(bob.json("POST", "/api/v1/portal/visits/custom-apps/" + c1, null, bob.csrf()).statusCode())
                .isEqualTo(204);
        anonymous().problem(anonymous().get("/api/v1/portal/interactions"), 401, "UNAUTHENTICATED");

        List<JsonNode> aliceRows = items(alice.tree(alice.get("/api/v1/portal/interactions")));
        // Unauthorized and archived projects never appear; shared custom apps appear for everyone.
        assertThat(keys(aliceRows)).doesNotContain(key("PROJECT", p2), key("PROJECT", p3));
        assertThat(keys(aliceRows)).contains(key("PROJECT", p1), key("CUSTOM_APP", c1), key("CUSTOM_APP", c2));

        JsonNode c1Row = row(aliceRows, "CUSTOM_APP", c1);
        assertThat(c1Row.path("visitCount").asLong()).isEqualTo(2);
        assertThat(c1Row.path("myVisitCount").asLong()).isEqualTo(1);
        assertThat(c1Row.path("likeCount").asLong()).isEqualTo(2);
        assertThat(c1Row.path("likedByMe").asBoolean()).isTrue();
        assertThat(c1Row.path("myLastVisitedAt").asText()).endsWith("Z");

        JsonNode p1Row = row(aliceRows, "PROJECT", p1);
        assertThat(p1Row.path("visitCount").asLong()).isEqualTo(2);
        assertThat(p1Row.path("myVisitCount").asLong()).isEqualTo(2);
        assertThat(p1Row.path("likeCount").asLong()).isEqualTo(1);
        assertThat(p1Row.path("likedByMe").asBoolean()).isFalse();

        JsonNode c2Row = row(aliceRows, "CUSTOM_APP", c2);
        assertThat(c2Row.path("visitCount").asLong()).isZero();
        assertThat(c2Row.path("myVisitCount").asLong()).isZero();
        assertThat(c2Row.path("likeCount").asLong()).isZero();
        assertThat(c2Row.path("myLastVisitedAt").isNull()).isTrue();

        // Sorted by the caller's last visit, never-visited targets last.
        assertThat(aliceRows.get(0).path("targetId").asText()).isEqualTo(Long.toString(c1));
        assertThat(aliceRows.get(1).path("targetId").asText()).isEqualTo(Long.toString(p1));
        assertThat(aliceRows.get(aliceRows.size() - 1).path("targetId").asText()).isEqualTo(Long.toString(c2));

        // Bob never sees alice's project but shares the same real custom-app counters.
        List<JsonNode> bobRows = items(bob.tree(bob.get("/api/v1/portal/interactions")));
        assertThat(keys(bobRows)).doesNotContain(key("PROJECT", p1), key("PROJECT", p3));
        assertThat(keys(bobRows)).contains(key("PROJECT", p2), key("CUSTOM_APP", c1), key("CUSTOM_APP", c2));
        assertThat(bobRows.get(0).path("targetId").asText()).isEqualTo(Long.toString(c1));
        assertThat(row(bobRows, "PROJECT", p2).path("myVisitCount").asLong()).isEqualTo(1);
        assertThat(row(bobRows, "PROJECT", p2).path("visitCount").asLong()).isEqualTo(1);
        assertThat(row(bobRows, "PROJECT", p2).path("likedByMe").asBoolean()).isFalse();
        assertThat(row(bobRows, "CUSTOM_APP", c1).path("visitCount").asLong()).isEqualTo(2);
        assertThat(row(bobRows, "CUSTOM_APP", c1).path("myVisitCount").asLong()).isEqualTo(1);
        assertThat(row(bobRows, "CUSTOM_APP", c1).path("likedByMe").asBoolean()).isTrue();
    }

    @Test
    @Order(4)
    void deletingACustomAppPhysicallyCascadesItsVisitsAndLikes() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        long c1 = appId("Toolbox");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_visits WHERE custom_app_id = ?",
                Integer.class, c1)).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_likes WHERE custom_app_id = ?",
                Integer.class, c1)).isPositive();

        String path = "/api/v1/portal/custom-apps/" + c1;
        String etag = admin.get(path).headers().firstValue("ETag").orElseThrow();
        assertThat(admin.json("DELETE", path, null, admin.csrf(), etag).statusCode()).isEqualTo(204);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_visits WHERE custom_app_id = ?",
                Integer.class, c1)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM portal_app_likes WHERE custom_app_id = ?",
                Integer.class, c1)).isZero();
        alice.problem(alice.get(path), 404, "CUSTOM_APP_NOT_FOUND");
        assertThat(keys(items(alice.tree(alice.get("/api/v1/portal/interactions")))))
                .doesNotContain(key("CUSTOM_APP", c1));
    }

    private static String key(String targetKind, long targetId) {
        return targetKind + ":" + targetId;
    }

    private static List<String> keys(List<JsonNode> rows) {
        List<String> keys = new ArrayList<>();
        for (JsonNode row : rows) {
            keys.add(row.path("targetKind").asText() + ":" + row.path("targetId").asText());
        }
        return keys;
    }

    private static JsonNode row(List<JsonNode> rows, String targetKind, long targetId) {
        return rows.stream().filter(candidate -> candidate.path("targetKind").asText().equals(targetKind)
                        && candidate.path("targetId").asText().equals(Long.toString(targetId)))
                .findFirst().orElseThrow();
    }

    private static List<JsonNode> items(JsonNode list) {
        List<JsonNode> items = new ArrayList<>();
        list.path("items").forEach(items::add);
        return items;
    }

    private long createApp(HttpBrowser admin, String name, String url) throws Exception {
        HttpResponse<String> response = admin.json("POST", "/api/v1/portal/custom-apps",
                Map.of("name", name, "description", "Interaction fixture.", "url", url), admin.csrf());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return Long.parseLong(admin.tree(response).path("id").asText());
    }

    /** One registered root per project keeps path hashes distinct without colliding with other tests. */
    private long seedProject(String name) {
        String slug = name.toLowerCase(java.util.Locale.ROOT).replace(' ', '-');
        String path = "/tmp/apphub-" + slug;
        jdbc.update("INSERT INTO project_roots (name, canonical_path, path_hash, created_by) VALUES (?, ?, ?, ?)",
                "Root " + name, path, sha256(path), adminId());
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots WHERE canonical_path = ?", Long.class, path);
        jdbc.update("INSERT INTO projects (root_id, name, relative_path, path_hash) VALUES (?, ?, ?, ?)",
                rootId, name, slug, sha256(slug));
        return projectId(name);
    }

    private void grantMembership(HttpBrowser admin, long projectId, String username) throws Exception {
        HttpResponse<String> granted = admin.json("PUT", "/api/v1/projects/" + projectId + "/members",
                Map.of("userId", Long.toString(userId(username)), "projectRole", "VIEWER", "capabilities", List.of()),
                admin.csrf(), "\"0\"");
        assertThat(granted.statusCode()).as(granted.body()).isEqualTo(200);
    }

    private void archiveProject(HttpBrowser admin, long projectId) throws Exception {
        String etag = admin.get("/api/v1/projects/" + projectId).headers().firstValue("ETag").orElseThrow();
        HttpResponse<String> archived = admin.json("POST", "/api/v1/projects/" + projectId + "/archive", null,
                admin.csrf(), etag);
        assertThat(archived.statusCode()).as(archived.body()).isEqualTo(204);
    }

    private long projectId(String name) {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
    }

    private long appId(String name) {
        return jdbc.queryForObject("SELECT id FROM portal_custom_apps WHERE name = ?", Long.class, name);
    }

    private String sha256(String value) {
        return jdbc.queryForObject("SELECT SHA2(?, 256)", String.class, value);
    }

    private long adminId() {
        return userId("admin");
    }

    private long userId(String username) {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = ?", Long.class, username);
    }

    private void ensureUser(String username, String role) throws Exception {
        Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM app_users WHERE username = ?",
                Integer.class, username);
        if (existing != null && existing > 0) {
            return;
        }
        HttpBrowser admin = admin();
        HttpResponse<String> created = admin.json("POST", "/api/v1/admin/users",
                Map.of("username", username, "password", USER_PASSWORD, "displayName", username, "globalRole", role),
                admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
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
