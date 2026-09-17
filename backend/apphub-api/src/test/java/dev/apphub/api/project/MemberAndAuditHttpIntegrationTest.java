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
 * Membership granting and audit reads over real HTTP and MySQL. Only a current administrator may grant
 * membership, capabilities must fit the granted role, and grants take effect immediately.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MemberAndAuditHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_member_test")
            .withUsername("apphub_member")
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
    void onlyAdminsGrantMembershipAndCapabilitiesMustFitTheRole() throws Exception {
        HttpBrowser admin = admin();
        long projectId = prepareProject(admin);
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        String path = "/api/v1/projects/" + projectId + "/members";

        // A non-member cannot even see the registry, and therefore cannot grant themselves anything.
        alice.problem(alice.get(path), 404, "PROJECT_NOT_FOUND");
        bob.problem(bob.json("PUT", path,
                Map.of("userId", Long.toString(userId("bob")), "projectRole", "MAINTAINER",
                        "capabilities", List.of("DEPLOY_PROD")), bob.csrf(), "\"0\""), 404, "PROJECT_NOT_FOUND");

        HttpResponse<String> empty = admin.get(path);
        assertThat(empty.statusCode()).as(empty.body()).isEqualTo(200);
        assertThat(admin.tree(empty).path("items")).isEmpty();
        assertThat(admin.tree(empty).path("version").asLong()).isZero();
        assertThat(empty.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"0\"");

        // Capabilities are checked against the role they hang off.
        admin.problem(admin.json("PUT", path, member("alice", "VIEWER", List.of("DEPLOY_PROD")), admin.csrf(), "\"0\""),
                409, "CAPABILITY_ROLE_MISMATCH");
        admin.problem(admin.json("PUT", path, member("alice", "OPERATOR", List.of("CLEANUP")), admin.csrf(), "\"0\""),
                409, "CAPABILITY_ROLE_MISMATCH");
        admin.problem(admin.json("PUT", path, member("alice", "VIEWER", List.of("NOT_A_CAPABILITY")),
                admin.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        admin.problem(admin.json("PUT", path, member("alice", "OWNER", List.of()), admin.csrf(), "\"0\""),
                400, "INVALID_REQUEST");
        admin.problem(admin.json("PUT", path, Map.of("userId", "999999", "projectRole", "VIEWER",
                "capabilities", List.of()), admin.csrf(), "\"0\""), 404, "USER_NOT_FOUND");
        admin.problem(admin.json("PUT", path, member("alice", "VIEWER", List.of()), admin.csrf(), "\"9\""),
                412, "PRECONDITION_FAILED");

        HttpResponse<String> granted = admin.json("PUT", path,
                member("alice", "MAINTAINER", List.of("CLEANUP", "SECRET_REVEAL")), admin.csrf(), "\"0\"");
        assertThat(granted.statusCode()).as(granted.body()).isEqualTo(200);
        JsonNode member = admin.tree(granted);
        assertThat(member.path("userId").asText()).isEqualTo(Long.toString(userId("alice")));
        assertThat(member.path("projectRole").asText()).isEqualTo("MAINTAINER");
        assertThat(member.path("capabilities").toString()).isEqualTo("[\"CLEANUP\",\"SECRET_REVEAL\"]");

        // The grant changes the registry version, so a second edit must use the new ETag.
        HttpResponse<String> registry = admin.get(path);
        assertThat(admin.tree(registry).path("version").asLong()).isEqualTo(1);
        assertThat(registry.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"1\"");
        admin.problem(admin.json("PUT", path, member("bob", "VIEWER", List.of()), admin.csrf(), "\"0\""),
                412, "PRECONDITION_FAILED");
    }

    @Test
    @Order(2)
    void grantedAuthorityTakesEffectImmediatelyAndIsRevokedImmediately() throws Exception {
        HttpBrowser admin = admin();
        long projectId = sharedProject();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        String scriptPath = "/api/v1/projects/" + projectId + "/scripts";

        // Alice now holds MAINTAINER, so she can edit project metadata but still not administer the registry.
        alice.problem(alice.get("/api/v1/projects/" + projectId + "/members"), 403, "FORBIDDEN");
        HttpResponse<String> tagged = alice.json("PUT", "/api/v1/projects/" + projectId + "/tags",
                Map.of("tags", List.of("granted")), alice.csrf(), "\"1\"");
        assertThat(tagged.statusCode()).as(tagged.body()).isEqualTo(200);

        // Dropping her to VIEWER with no capabilities revokes the same authority on the next request.
        long registryVersion = admin.tree(admin.get("/api/v1/projects/" + projectId + "/members"))
                .path("version").asLong();
        assertThat(admin.json("PUT", "/api/v1/projects/" + projectId + "/members",
                member("alice", "VIEWER", List.of()), admin.csrf(), "\"" + registryVersion + "\"")
                .statusCode()).isEqualTo(200);
        HttpResponse<String> after = alice.get("/api/v1/projects/" + projectId);
        assertThat(after.statusCode()).isEqualTo(200);
        alice.problem(alice.json("PUT", "/api/v1/projects/" + projectId + "/tags",
                Map.of("tags", List.of("revoked")), alice.csrf(), "\"5\""), 403, "FORBIDDEN");
        assertThat(alice.get(scriptPath).statusCode()).isEqualTo(200);
    }

    @Test
    @Order(3)
    void auditReadsAreAdminOnlyFilterableAndNeverLeakSecrets() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);

        alice.problem(alice.get("/api/v1/audit-events"), 403, "FORBIDDEN");
        anonymous().problem(anonymous().get("/api/v1/audit-events"), 401, "UNAUTHENTICATED");

        HttpResponse<String> page = admin.get("/api/v1/audit-events?size=100");
        assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
        JsonNode body = admin.tree(page);
        assertThat(body.path("total").asLong()).isPositive();
        JsonNode newest = body.path("items").get(0);
        assertThat(newest.path("id").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(newest.path("action").asText()).isNotBlank();
        assertThat(newest.path("targetType").asText()).isNotBlank();
        assertThat(newest.path("traceId").asText()).isNotBlank();
        assertThat(newest.path("createdAt").asText()).endsWith("Z");
        assertThat(newest.path("outcome").asText()).isIn("SUCCESS", "FAILURE", "DENIED", "UNKNOWN");
        assertThat(page.body()).doesNotContain(ADMIN_PASSWORD, USER_PASSWORD, "database-test-password",
                "password_hash", "$2a$", "java.lang.", "SELECT ");

        long projectId = sharedProject();
        JsonNode byProject = admin.tree(admin.get("/api/v1/audit-events?projectId=" + projectId + "&size=100"));
        assertThat(byProject.path("total").asLong()).isPositive();
        for (JsonNode event : byProject.path("items")) {
            assertThat(event.path("projectId").asText()).isEqualTo(Long.toString(projectId));
        }
        JsonNode byAction = admin.tree(admin.get(
                "/api/v1/audit-events?projectId=" + projectId + "&action=MEMBER_UPDATE&size=100"));
        assertThat(byAction.path("total").asLong()).isPositive();
        for (JsonNode event : byAction.path("items")) {
            assertThat(event.path("action").asText()).isEqualTo("MEMBER_UPDATE");
        }
        JsonNode byActor = admin.tree(admin.get("/api/v1/audit-events?actorId=" + adminId() + "&size=100"));
        assertThat(byActor.path("total").asLong()).isPositive();
        for (JsonNode event : byActor.path("items")) {
            assertThat(event.path("actorId").asText()).isEqualTo(Long.toString(adminId()));
        }

        // Time filtering excludes everything before now, and an inverted range is a client error.
        assertThat(admin.tree(admin.get("/api/v1/audit-events?from=2999-01-01T00:00:00Z")).path("total").asLong())
                .isZero();
        admin.problem(admin.get("/api/v1/audit-events?from=2026-01-02T00:00:00Z&to=2026-01-01T00:00:00Z"),
                400, "INVALID_REQUEST");
        admin.problem(admin.get("/api/v1/audit-events?size=101"), 400, "INVALID_REQUEST");
    }

    private Map<String, Object> member(String username, String role, List<String> capabilities) {
        return Map.of("userId", Long.toString(userId(username)), "projectRole", role, "capabilities", capabilities);
    }

    private long prepareProject(HttpBrowser admin) throws Exception {
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Member root', '/tmp/apphub-member-root', SHA2('/tmp/apphub-member-root', 256), ?)
                """, adminId());
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Member root'", Long.class);
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, 'Member project', 'member-project', SHA2('member-project', 256))
                """, rootId);
        return sharedProject();
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Member project'", Long.class);
    }

    private long adminId() {
        return userId("admin");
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
