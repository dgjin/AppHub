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
 * Multi-user project authorization over real HTTP and MySQL: listing scope, concealment of unauthorized
 * projects, role separation, private favorites, portal visibility, live revocation and archival history.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ProjectAuthorizationHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_project_authz_test")
            .withUsername("apphub_authz")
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
    void listingIsScopedToCurrentMembershipIncludingFiltersAndTotals() throws Exception {
        HttpBrowser admin = admin();
        long aliceId = createUser(admin, "alice", "USER");
        long bobId = createUser(admin, "bob", "USER");

        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Test root', '/tmp/apphub-authz-root', SHA2('/tmp/apphub-authz-root', 256), ?)
                """, adminId());
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Test root'", Long.class);
        long shared = insertProject(rootId, "Shared project", "shared");
        long restricted = insertProject(rootId, "Restricted project", "restricted");
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'VIEWER')",
                shared, aliceId);
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'MAINTAINER')",
                shared, bobId);
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'MAINTAINER')",
                restricted, bobId);

        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);

        JsonNode alicePage = alice.tree(alice.get("/api/v1/projects?size=50"));
        assertThat(alicePage.path("total").asLong()).isEqualTo(1);
        assertThat(alicePage.path("items")).hasSize(1);
        assertThat(alicePage.path("items").get(0).path("name").asText()).isEqualTo("Shared project");

        JsonNode bobPage = bob.tree(bob.get("/api/v1/projects?size=50"));
        assertThat(bobPage.path("total").asLong()).isEqualTo(2);

        JsonNode adminPage = admin.tree(admin.get("/api/v1/projects?size=50"));
        assertThat(adminPage.path("total").asLong()).isEqualTo(2);

        // Filters apply inside the authorization scope, and unknown sort fields are rejected.
        assertThat(bob.tree(bob.get("/api/v1/projects?ecosystem=UNKNOWN&size=50")).path("total").asLong())
                .isEqualTo(2);
        assertThat(bob.tree(bob.get("/api/v1/projects?status=SUCCEEDED&size=50")).path("total").asLong()).isZero();
        bob.problem(bob.get("/api/v1/projects?sort=relativePath"), 400, "INVALID_REQUEST");

        // Detail carries the aggregate ETag and never exposes an absolute path.
        HttpResponse<String> detail = alice.get("/api/v1/projects/" + sharedProject());
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"0\"");
        JsonNode project = alice.tree(detail);
        assertThat(project.path("relativePath").asText()).isEqualTo("shared");
        assertThat(project.path("scanStatus").asText()).isEqualTo("PENDING");
        assertThat(project.path("isFavorite").asBoolean()).isFalse();
        assertThat(project.path("deploymentTargets")).isEmpty();
        assertThat(project.path("process").isNull()).isTrue();
        assertThat(detail.body()).doesNotContain("/tmp/apphub-authz-root");
    }

    @Test
    @Order(2)
    void unauthorizedProjectsAreConcealedAsNotFound() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        alice.problem(alice.get("/api/v1/projects/" + restrictedProject()), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.json("PUT", "/api/v1/projects/" + restrictedProject() + "/favorite",
                Map.of("favorite", true), alice.csrf()), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.json("PUT", "/api/v1/projects/" + restrictedProject() + "/tags",
                Map.of("tags", List.of("x")), alice.csrf(), "\"0\""), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get("/api/v1/projects/" + restrictedProject() + "/portal"), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get("/api/v1/projects/999999"), 404, "PROJECT_NOT_FOUND");
    }

    @Test
    @Order(3)
    void roleSeparatesReadingFromEditingAndStalePreconditionsAreRejected() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);

        // A reader may not edit shared metadata.
        alice.problem(alice.json("PUT", "/api/v1/projects/" + sharedProject() + "/tags",
                Map.of("tags", List.of("self-elevated")), alice.csrf(), "\"0\""), 403, "FORBIDDEN");

        HttpResponse<String> saved = bob.json("PUT", "/api/v1/projects/" + sharedProject() + "/tags",
                Map.of("tags", List.of("alpha", "beta")), bob.csrf(), "\"0\"");
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        JsonNode tags = bob.tree(saved);
        assertThat(tags.path("tags")).hasSize(2);
        assertThat(tags.path("tags").get(0).asText()).isEqualTo("alpha");

        // Re-saving the same set is idempotent; a stale precondition is refused.
        HttpResponse<String> again = bob.json("PUT", "/api/v1/projects/" + sharedProject() + "/tags",
                Map.of("tags", List.of("beta", "alpha")), bob.csrf(), "\"0\"");
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(bob.tree(again).path("tags")).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_tags WHERE project_id = ?", Integer.class,
                sharedProject())).isEqualTo(2);
        bob.problem(bob.send("PUT", "/api/v1/projects/" + sharedProject() + "/tags", "application/json",
                json.writeValueAsString(Map.of("tags", List.of("gamma"))), bob.csrf(), null, "\"7\""),
                412, "PRECONDITION_FAILED");
        bob.problem(bob.send("PUT", "/api/v1/projects/" + sharedProject() + "/tags", "application/json",
                json.writeValueAsString(Map.of("tags", List.of("gamma"))), bob.csrf(), null, "7"),
                400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", "/api/v1/projects/" + sharedProject() + "/tags",
                Map.of("tags", List.of("x".repeat(41))), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");

        // The project detail now reports the stored tags.
        JsonNode detail = alice.tree(alice.get("/api/v1/projects/" + sharedProject()));
        assertThat(detail.path("tags")).hasSize(2);
    }

    @Test
    @Order(4)
    void favoritesArePrivateToTheCallingUserAndIdempotent() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);

        HttpResponse<String> set = alice.json("PUT", "/api/v1/projects/" + sharedProject() + "/favorite",
                Map.of("favorite", true), alice.csrf());
        assertThat(set.statusCode()).isEqualTo(200);
        assertThat(alice.tree(set).path("favorite").asBoolean()).isTrue();
        assertThat(alice.json("PUT", "/api/v1/projects/" + sharedProject() + "/favorite",
                Map.of("favorite", true), alice.csrf()).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_favorites WHERE project_id = ?", Integer.class,
                sharedProject())).isEqualTo(1);

        // Bob's view of the same project is unaffected by Alice's favorite.
        assertThat(alice.tree(alice.get("/api/v1/projects/" + sharedProject())).path("isFavorite").asBoolean()).isTrue();
        assertThat(bob.tree(bob.get("/api/v1/projects/" + sharedProject())).path("isFavorite").asBoolean()).isFalse();
        assertThat(alice.tree(alice.get("/api/v1/projects?favorite=true")).path("total").asLong()).isEqualTo(1);
        assertThat(bob.tree(bob.get("/api/v1/projects?favorite=true")).path("total").asLong()).isZero();

        HttpResponse<String> cleared = alice.json("PUT", "/api/v1/projects/" + sharedProject() + "/favorite",
                Map.of("favorite", false), alice.csrf());
        assertThat(cleared.statusCode()).isEqualTo(200);
        assertThat(alice.tree(cleared).path("favorite").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_favorites", Integer.class)).isZero();
    }

    @Test
    @Order(5)
    void portalEntriesFollowCurrentAuthorizationAndRejectCredentialLinks() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);

        // A reader cannot publish, and no entry exists before the first save.
        alice.problem(alice.json("PUT", "/api/v1/projects/" + sharedProject() + "/portal",
                portalBody("Shared", true, 0), alice.csrf(), "\"0\""), 403, "FORBIDDEN");
        alice.problem(alice.get("/api/v1/projects/" + sharedProject() + "/portal"), 404, "PORTAL_NOT_FOUND");

        HttpResponse<String> created = bob.send("PUT", "/api/v1/projects/" + sharedProject() + "/portal",
                "application/json", json.writeValueAsString(withCategory(portalBody("Shared app", true, 0), "TOOLS")),
                bob.csrf(), null, "\"0\"");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        // An inserted row keeps version 0; the version advances only when the stored row is updated.
        assertThat(bob.tree(created).path("version").asLong()).isZero();

        // A viewer can read the entry but not modify it.
        HttpResponse<String> read = alice.get("/api/v1/projects/" + sharedProject() + "/portal");
        assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
        assertThat(alice.tree(read).path("title").asText()).isEqualTo("Shared app");
        // The frozen contract declares an ETag on this read; it is the portal row
        // version, which is exactly the precondition the next replace must carry.
        assertThat(read.headers().firstValue("ETag")).contains("\"0\"");

        // A stale header is 412; a body version disagreeing with a correct header is 409.
        bob.problem(bob.send("PUT", "/api/v1/projects/" + sharedProject() + "/portal", "application/json",
                json.writeValueAsString(portalBody("Shared app", true, 9)), bob.csrf(), null, "\"9\""),
                412, "PRECONDITION_FAILED");
        bob.problem(bob.send("PUT", "/api/v1/projects/" + sharedProject() + "/portal", "application/json",
                json.writeValueAsString(portalBody("Shared app", true, 9)), bob.csrf(), null, "\"0\""),
                409, "CONFLICT");

        // A genuine change advances the stored version, which the next precondition must reflect.
        HttpResponse<String> updated = bob.send("PUT", "/api/v1/projects/" + sharedProject() + "/portal",
                "application/json", json.writeValueAsString(portalBody("Shared app v2", true, 0)),
                bob.csrf(), null, "\"0\"");
        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
        assertThat(bob.tree(updated).path("title").asText()).isEqualTo("Shared app v2");
        assertThat(bob.tree(updated).path("version").asLong()).isEqualTo(1);
        // The read ETag advances with the stored row, in lockstep with the PUT response.
        HttpResponse<String> afterUpdate = alice.get("/api/v1/projects/" + sharedProject() + "/portal");
        assertThat(afterUpdate.headers().firstValue("ETag")).contains("\"1\"");

        // Links carrying credentials, and non-HTTP schemes, are refused.
        bob.problem(bob.send("PUT", "/api/v1/projects/" + sharedProject() + "/portal", "application/json",
                json.writeValueAsString(Map.of("title", "x", "description", "", "category", "", "iconType",
                        "DEFAULT", "externalUrl", "https://user:secret@example.invalid/", "docUrl", "",
                        "published", true, "badge", "", "version", 1)), bob.csrf(), null, "\"1\""),
                400, "INVALID_REQUEST");
        bob.problem(bob.send("PUT", "/api/v1/projects/" + sharedProject() + "/portal", "application/json",
                json.writeValueAsString(Map.of("title", "x", "description", "", "category", "", "iconType",
                        "DEFAULT", "externalUrl", "file:///etc/passwd", "docUrl", "", "published", true,
                        "badge", "", "version", 1)), bob.csrf(), null, "\"1\""),
                400, "INVALID_REQUEST");

        // Publish a second entry, in a different category, on a project Alice cannot see.
        assertThat(bob.send("PUT", "/api/v1/projects/" + restrictedProject() + "/portal", "application/json",
                json.writeValueAsString(withCategory(portalBody("Restricted app", true, 0), "OPS")),
                bob.csrf(), null, "\"0\"").statusCode()).isEqualTo(200);
        alice.problem(alice.get("/api/v1/projects/" + restrictedProject() + "/portal"), 404, "PROJECT_NOT_FOUND");

        // Portal listing applies the same membership filter and hides unpublished entries.
        JsonNode bobApps = bob.tree(bob.get("/api/v1/portal/apps?size=50"));
        assertThat(bobApps.path("total").asLong()).isEqualTo(2);
        JsonNode aliceApps = alice.tree(alice.get("/api/v1/portal/apps?size=50"));
        assertThat(aliceApps.path("total").asLong()).isEqualTo(1);
        assertThat(aliceApps.path("items").get(0).path("projectId").asText())
                .isEqualTo(Long.toString(sharedProject()));
        assertThat(alice.tree(alice.get("/api/v1/portal/apps?category=NONE")).path("total").asLong()).isZero();
        assertThat(bob.tree(bob.get("/api/v1/portal/apps?category=TOOLS")).path("total").asLong()).isEqualTo(1);
    }

    private Map<String, Object> withCategory(Map<String, Object> body, String category) {
        Map<String, Object> copy = new java.util.LinkedHashMap<>(body);
        copy.put("category", category);
        return copy;
    }

    @Test
    @Order(6)
    void revocationEndsAccessOnTheNextRequestWithoutWaitingForExpiry() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser bob = login("bob", USER_PASSWORD);
        assertThat(bob.get("/api/v1/projects/" + restrictedProject()).statusCode()).isEqualTo(200);

        HttpResponse<String> disabled = admin.send("PUT", "/api/v1/admin/users/" + userId("bob"),
                "application/json", json.writeValueAsString(Map.of("enabled", false, "globalRole", "USER")),
                admin.csrf(), null, "\"0\"");
        assertThat(disabled.statusCode()).as(disabled.body()).isEqualTo(200);

        bob.problem(bob.get("/api/v1/projects"), 401, "UNAUTHENTICATED");
        bob.problem(bob.get("/api/v1/projects/" + restrictedProject()), 401, "UNAUTHENTICATED");
        // Only the revoked account's server-side session is destroyed; the administrator keeps working.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME = 'bob'",
                Integer.class)).isZero();
        assertThat(admin.get("/api/v1/projects?size=50").statusCode()).isEqualTo(200);
    }

    @Test
    @Order(7)
    void archivalRequiresAdminPreconditionsAndPreservesHistory() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser admin = admin();

        alice.problem(alice.send("POST", "/api/v1/projects/" + sharedProject() + "/archive", null, "",
                alice.csrf(), null, "\"0\""), 403, "FORBIDDEN");
        alice.problem(alice.send("POST", "/api/v1/projects/" + restrictedProject() + "/archive", null, "",
                alice.csrf(), null, "\"0\""), 404, "PROJECT_NOT_FOUND");
        admin.problem(admin.send("POST", "/api/v1/projects/" + sharedProject() + "/archive", null, "",
                admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.send("POST", "/api/v1/projects/" + sharedProject() + "/archive", null, "",
                admin.csrf(), null, "\"9\""), 412, "PRECONDITION_FAILED");

        HttpResponse<String> archived = admin.send("POST", "/api/v1/projects/" + sharedProject() + "/archive",
                null, "", admin.csrf(), null, "\"0\"");
        assertThat(archived.statusCode()).as(archived.body()).isEqualTo(204);
        assertThat(archived.body()).isEmpty();

        // The project leaves the default listing but its row, members and audit history remain.
        assertThat(admin.tree(admin.get("/api/v1/projects?size=50")).path("total").asLong()).isEqualTo(1);
        assertThat(alice.tree(alice.get("/api/v1/projects?size=50")).path("total").asLong()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM projects WHERE id = ?", Integer.class, sharedProject()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_members WHERE project_id = ?", Integer.class,
                sharedProject())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'PROJECT_ARCHIVE'",
                Integer.class)).isEqualTo(1);
        JsonNode archivedDetail = alice.tree(alice.get("/api/v1/projects/" + sharedProject()));
        assertThat(archivedDetail.path("archived").asBoolean()).isTrue();
    }

    private Map<String, Object> portalBody(String title, boolean published, long version) {
        return Map.of("title", title, "description", "d", "category", "TOOLS", "iconType", "WEB",
                "externalUrl", "https://example.invalid/app", "docUrl", "", "published", published,
                "badge", "", "version", version);
    }

    /** Fixtures are created once in the first step; later steps resolve them by name. */
    private long sharedProject() {
        return projectId("Shared project");
    }

    private long restrictedProject() {
        return projectId("Restricted project");
    }

    private long projectId(String name) {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
    }

    private long insertProject(long rootId, String name, String relativePath) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, ?, ?, SHA2(?, 256))
                """, rootId, name, relativePath, relativePath);
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
    }

    private long adminId() {
        return userId("admin");
    }

    private long userId(String username) {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = ?", Long.class, username);
    }

    private long createUser(HttpBrowser admin, String username, String role) throws Exception {
        HttpResponse<String> response = admin.json("POST", "/api/v1/admin/users",
                Map.of("username", username, "password", USER_PASSWORD, "displayName", username,
                        "globalRole", role), admin.csrf());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return Long.parseLong(admin.tree(response).path("id").asText());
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
}
