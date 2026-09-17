package dev.apphub.api.secret;

import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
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
 * Secret lifecycle over real HTTP: capability separation, immutable encrypted versions, audited reveal, and
 * proof that no plaintext or ciphertext metadata escapes through responses, audit rows or the store on disk.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SecretHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final String VALUE = "plaintext-marker-9a7f-not-a-mask";
    private static final Path STORE = createStore();
    private static final String MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_secret_test")
            .withUsername("apphub_secret")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("apphub.secrets.directory", STORE::toString);
        properties.add("apphub.secrets.master-key", () -> MASTER_KEY);
    }

    private static Path createStore() {
        try {
            return Files.createTempDirectory("apphub-secret-store").toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare the secret store", failure);
        }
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
    void onlySecretManageMayChangeValuesAndMasksAreNeverStored() throws Exception {
        HttpBrowser admin = admin();
        prepareFixtures(admin);
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProject();
        String path = secrets(projectId, "DATABASE_URL");

        // A maintainer without SECRET_MANAGE cannot change a value.
        alice.problem(alice.json("PUT", path, Map.of("baseVersion", 0, "op", "set", "value", VALUE),
                alice.csrf()), 403, "FORBIDDEN");

        HttpResponse<String> stored = bob.json("PUT", path,
                Map.of("baseVersion", 0, "op", "set", "value", VALUE), bob.csrf());
        assertThat(stored.statusCode()).as(stored.body()).isEqualTo(200);
        JsonNode meta = bob.tree(stored);
        assertThat(meta.path("state").asText()).isEqualTo("SET");
        assertThat(meta.path("version").asLong()).isEqualTo(1);
        assertThat(meta.path("currentVersionId").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(stored.body()).doesNotContain(VALUE, "storageKey", "ciphertext", "master:v1");

        // Masks, placeholders, stale preconditions and oversized values are all refused.
        bob.problem(bob.json("PUT", path, Map.of("baseVersion", 0, "op", "set", "value", VALUE), bob.csrf()),
                409, "CONFLICT");
        for (String mask : List.of("****", "  ****  ", "changeme")) {
            bob.problem(bob.json("PUT", path, Map.of("baseVersion", 1, "op", "set", "value", mask), bob.csrf()),
                    400, "INVALID_REQUEST");
        }
        bob.problem(bob.json("PUT", path,
                Map.of("baseVersion", 1, "op", "set", "value", "x".repeat(65_537)), bob.csrf()),
                413, "CONTENT_TOO_LARGE");
        bob.problem(bob.json("PUT", secrets(projectId, "ABSENT"),
                Map.of("baseVersion", 0, "op", "keep"), bob.csrf()), 404, "SECRET_NOT_FOUND");

        // keep changes nothing and creates no version.
        HttpResponse<String> kept = bob.json("PUT", path, Map.of("baseVersion", 1, "op", "keep"), bob.csrf());
        assertThat(kept.statusCode()).as(kept.body()).isEqualTo(200);
        assertThat(bob.tree(kept).path("version").asLong()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM secret_versions", Integer.class)).isEqualTo(1);
    }

    @Test
    @Order(2)
    void onlySecretRevealReturnsPlaintextAndTheAuditNeverCarriesIt() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpBrowser carol = login("carol", USER_PASSWORD);
        HttpBrowser alice = login("alice", USER_PASSWORD);
        long projectId = sharedProject();
        String path = secrets(projectId, "DATABASE_URL");
        String versionId = jdbc.queryForObject("SELECT id FROM secret_versions", Long.class).toString();

        // SECRET_MANAGE does not imply reveal.
        bob.problem(bob.json("POST", path + "/reveal",
                Map.of("secretVersionId", versionId, "reason", "checking"), bob.csrf()), 403, "FORBIDDEN");
        carol.problem(carol.json("POST", path + "/reveal",
                Map.of("secretVersionId", versionId, "reason", "   "), carol.csrf()), 400, "INVALID_REQUEST");

        HttpResponse<String> revealed = carol.json("POST", path + "/reveal",
                Map.of("secretVersionId", versionId, "reason", "operator verification"), carol.csrf());
        assertThat(revealed.statusCode()).as(revealed.body()).isEqualTo(200);
        assertThat(carol.tree(revealed).path("value").asText()).isEqualTo(VALUE);
        assertThat(revealed.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");

        // A version from another project is never revealable through this secret.
        long otherProject = otherProject();
        String otherPath = secrets(otherProject, "OTHER_SECRET");
        assertThat(admin.json("PUT", otherPath, Map.of("baseVersion", 0, "op", "set", "value", "other-value-1"),
                admin.csrf()).statusCode()).isEqualTo(200);
        carol.problem(carol.json("POST", path + "/reveal",
                Map.of("secretVersionId", jdbc.queryForObject("SELECT MAX(id) FROM secret_versions", Long.class)
                        .toString(), "reason", "cross project"), carol.csrf()), 404, "SECRET_VERSION_NOT_FOUND");

        // Listing is metadata only, for a viewer without any secret capability.
        HttpResponse<String> list = alice.get("/api/v1/projects/" + projectId + "/secrets");
        assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
        assertThat(alice.tree(list).path("items").get(0).path("name").asText()).isEqualTo("DATABASE_URL");
        assertThat(list.body()).doesNotContain(VALUE, "storageKey", "ciphertextDigest", "master:v1");

        // Neither the audit trail nor the store on disk ever holds the plaintext.
        List<String> auditDetails = jdbc.queryForList("""
                SELECT details FROM audit_events WHERE action IN ('SECRET_SET', 'SECRET_REVEAL', 'SECRET_DELETE')
                """, String.class);
        assertThat(auditDetails).isNotEmpty();
        assertThat(String.join("\n", auditDetails)).doesNotContain(VALUE);
        try (Stream<Path> files = Files.walk(STORE)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1))
                        .doesNotContain(VALUE, "plaintext-marker");
            }
        }

        // Logical deletion keeps history revealable for job/rollback references that pinned it.
        HttpResponse<String> deleted = bob.json("PUT", path, Map.of("baseVersion", 1, "op", "delete"), bob.csrf());
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(200);
        assertThat(bob.tree(deleted).path("state").asText()).isEqualTo("DELETED");
        HttpResponse<String> historical = carol.json("POST", path + "/reveal",
                Map.of("secretVersionId", versionId, "reason", "verifying pinned history"), carol.csrf());
        assertThat(historical.statusCode()).as(historical.body()).isEqualTo(200);
        assertThat(carol.tree(historical).path("value").asText()).isEqualTo(VALUE);
    }

    private String secrets(long projectId, String name) {
        return "/api/v1/projects/" + projectId + "/secrets/" + name;
    }

    private void prepareFixtures(HttpBrowser admin) throws Exception {
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        createUser(admin, "carol", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Secret root', '/tmp/apphub-secret-root', SHA2('/tmp/apphub-secret-root', 256), ?)
                """, userId("admin"));
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Secret root'", Long.class);
        long shared = insertProject(rootId, "Secret project", "secret-project");
        insertProject(rootId, "Other project", "other-project");
        grant(admin, shared, "alice", "MAINTAINER", List.of());
        grant(admin, shared, "bob", "MAINTAINER", List.of("SECRET_MANAGE"));
        grant(admin, shared, "carol", "MAINTAINER", List.of("SECRET_REVEAL"));
    }

    private void grant(HttpBrowser admin, long projectId, String username, String role, List<String> capabilities)
            throws Exception {
        HttpResponse<String> response = admin.json("PUT", "/api/v1/projects/" + projectId + "/members",
                Map.of("userId", Long.toString(userId(username)), "projectRole", role, "capabilities", capabilities),
                admin.csrf(), "\"" + jdbc.queryForObject("SELECT version FROM projects WHERE id = ?", Long.class,
                        projectId) + "\"");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    private long insertProject(long rootId, String name, String relativePath) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, ?, ?, SHA2(?, 256))
                """, rootId, name, relativePath, relativePath);
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Secret project'", Long.class);
    }

    private long otherProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Other project'", Long.class);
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
}
