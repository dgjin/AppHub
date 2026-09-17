package dev.apphub.api.config;

import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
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
 * Structured configuration versions over real HTTP: keep/set/delete resolution, exact secret-version
 * pinning, capability separation, mask rejection and immutable history.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConfigVersionHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final String SECRET_VALUE = "postgres://plaintext-marker-5c1";
    private static final Path SNAPSHOTS = createDirectory("apphub-config-snapshots");
    private static final Path SECRETS = createDirectory("apphub-config-secrets");
    private static final String MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_config_test")
            .withUsername("apphub_config")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("apphub.configs.directory", SNAPSHOTS::toString);
        properties.add("apphub.secrets.directory", SECRETS::toString);
        properties.add("apphub.secrets.master-key", () -> MASTER_KEY);
    }

    private static Path createDirectory(String prefix) {
        try {
            return Files.createTempDirectory(prefix).toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare " + prefix, failure);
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
    void omittedKeysAreKeptAndSecretReferencesRequireTheirOwnCapability() throws Exception {
        HttpBrowser admin = admin();
        prepareFixtures(admin);
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProject();
        String path = "/api/v1/projects/" + projectId + "/config-versions";

        // Ordinary fields need only the edit role, and the first creation uses baseVersion 0.
        Map<String, Object> first = create(".env", 0, Map.of("APP_PORT", set(8080)), Map.of());
        HttpResponse<String> created = alice.json("POST", path, first, alice.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode version = alice.tree(created);
        assertThat(version.path("versionNo").asInt()).isEqualTo(1);
        assertThat(version.path("fields").path("APP_PORT").asInt()).isEqualTo(8080);
        assertThat(version.path("secrets").isObject()).isTrue();
        assertThat(version.path("contentDigest").asText()).matches("sha256:[a-f0-9]{64}");
        alice.problem(alice.json("POST", path, first, alice.csrf()), 409, "CONFLICT");

        // A secret version is created through the separate secret API and pinned by exact id.
        HttpResponse<String> secret = admin.json("PUT", "/api/v1/projects/" + projectId + "/secrets/DATABASE_URL",
                Map.of("baseVersion", 0, "op", "set", "value", SECRET_VALUE), admin.csrf());
        assertThat(secret.statusCode()).as(secret.body()).isEqualTo(200);
        String secretVersionId = admin.tree(secret).path("currentVersionId").asText();

        // A maintainer without SECRET_MANAGE cannot introduce or change a secret reference.
        alice.problem(alice.json("POST", path, create(".env", 1, Map.of("APP_PORT", keep()),
                Map.of("DATABASE_URL", secretSet(secretVersionId))), alice.csrf()), 403, "FORBIDDEN");

        Map<String, Object> second = create(".env", 1,
                Map.of("APP_PORT", keep(), "LOG_LEVEL", set("info")),
                Map.of("DATABASE_URL", secretSet(secretVersionId)));
        HttpResponse<String> incremented = bob.json("POST", path, second, bob.csrf());
        assertThat(incremented.statusCode()).as(incremented.body()).isEqualTo(201);
        JsonNode second2 = bob.tree(incremented);
        assertThat(second2.path("versionNo").asInt()).isEqualTo(2);
        assertThat(second2.path("fields").path("APP_PORT").asInt()).isEqualTo(8080);
        assertThat(second2.path("fields").path("LOG_LEVEL").asText()).isEqualTo("info");
        assertThat(second2.path("secrets").path("DATABASE_URL").path("state").asText()).isEqualTo("SET");
        assertThat(second2.path("secrets").path("DATABASE_URL").path("secretVersionId").asText())
                .isEqualTo(secretVersionId);
        assertThat(incremented.body()).doesNotContain(SECRET_VALUE);

        // Omitting the secret key keeps the pinned reference; deleting a field removes only that field.
        Map<String, Object> third = create(".env", 2,
                Map.of("APP_PORT", keep(), "LOG_LEVEL", delete()), Map.of());
        HttpResponse<String> trimmed = bob.json("POST", path, third, bob.csrf());
        assertThat(trimmed.statusCode()).as(trimmed.body()).isEqualTo(201);
        JsonNode third2 = bob.tree(trimmed);
        assertThat(third2.path("versionNo").asInt()).isEqualTo(3);
        assertThat(third2.path("fields").has("LOG_LEVEL")).isFalse();
        assertThat(third2.path("secrets").path("DATABASE_URL").path("secretVersionId").asText())
                .isEqualTo(secretVersionId);
    }

    @Test
    @Order(2)
    void invalidChangesAreRefusedWithoutPartialSaves() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProject();
        String path = "/api/v1/projects/" + projectId + "/config-versions";
        int versionsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM config_versions", Integer.class);

        bob.problem(bob.json("POST", path, create(".env", 3, Map.of("ABSENT_KEY", keep()), Map.of()), bob.csrf()),
                400, "INVALID_REQUEST");
        bob.problem(bob.json("POST", path, create(".env", 3, Map.of(), Map.of("ABSENT_SECRET", keep())), bob.csrf()),
                400, "INVALID_REQUEST");
        // A secret reference can never be rewritten into an ordinary value.
        bob.problem(bob.json("POST", path, create(".env", 3,
                Map.of("DATABASE_URL", set("postgres://inline-is-forbidden")), Map.of()), bob.csrf()),
                400, "INVALID_REQUEST");
        // A mask or placeholder is not a value.
        bob.problem(bob.json("POST", path, create(".env", 3, Map.of("APP_PORT", set("****")), Map.of()),
                bob.csrf()), 400, "INVALID_REQUEST");
        bob.problem(bob.json("POST", path, create(".env", 3, Map.of("APP_PORT", set("changeme")), Map.of()),
                bob.csrf()), 400, "INVALID_REQUEST");
        // The same key cannot be both an ordinary field and a secret reference.
        bob.problem(bob.json("POST", path, create(".env", 3, Map.of("SHARED", set("value")),
                Map.of("SHARED", secretSet("1"))), bob.csrf()), 400, "INVALID_REQUEST");
        // A reference from another project's secret is refused.
        bob.problem(bob.json("POST", path, create(".env", 3, Map.of(),
                Map.of("DATABASE_URL", secretSet("999999"))), bob.csrf()), 404, "SECRET_VERSION_NOT_FOUND");
        // A submission that changes nothing is a conflict rather than an empty version.
        bob.problem(bob.json("POST", path, create(".env", 3, Map.of("APP_PORT", keep()), Map.of()),
                bob.csrf()), 409, "CONFLICT");
        // An absolute or traversing path is refused.
        bob.problem(bob.json("POST", path, create("../outside/.env", 3, Map.of("A", set("b")), Map.of()),
                bob.csrf()), 400, "INVALID_PATH");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM config_versions", Integer.class))
                .isEqualTo(versionsBefore);
        assertThat(jdbc.queryForObject("SELECT version FROM project_configs", Integer.class)).isEqualTo(3);
    }

    @Test
    @Order(3)
    void historyIsImmutableAndReadableWithoutRevealingSecrets() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        long projectId = sharedProject();
        String path = "/api/v1/projects/" + projectId + "/config-versions";

        HttpResponse<String> page = alice.get(path + "?relativePath=.env&size=10");
        assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
        JsonNode body = alice.tree(page);
        assertThat(body.path("total").asLong()).isEqualTo(3);
        assertThat(body.path("version").asLong()).isEqualTo(3);
        assertThat(body.path("currentVersionId").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(body.path("items").get(0).path("versionNo").asInt()).isEqualTo(3);
        assertThat(body.path("items").get(2).path("versionNo").asInt()).isEqualTo(1);
        assertThat(page.body()).doesNotContain(SECRET_VALUE, "storageKey", "master:v1");

        String oldest = body.path("items").get(2).path("id").asText();
        HttpResponse<String> single = alice.get(path + "/" + oldest);
        assertThat(single.statusCode()).as(single.body()).isEqualTo(200);
        assertThat(alice.tree(single).path("fields").path("APP_PORT").asInt()).isEqualTo(8080);
        assertThat(alice.tree(single).path("secrets").has("DATABASE_URL")).isFalse();

        // Version resources are immutable: no update or delete method exists.
        alice.problem(alice.json("PUT", path + "/" + oldest, Map.of(), alice.csrf()), 405, "METHOD_NOT_ALLOWED");
        alice.problem(alice.send("DELETE", path + "/" + oldest, null, "", alice.csrf()), 405, "METHOD_NOT_ALLOWED");

        // Nothing on disk or in the snapshot rows carries the secret plaintext.
        try (Stream<Path> files = Files.walk(SNAPSHOTS)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file)).doesNotContain(SECRET_VALUE, "plaintext-marker");
            }
        }
        assertThat(jdbc.queryForList("SELECT storage_key FROM config_versions", String.class))
                .allMatch(key -> key.matches("[1-9][0-9]*/[1-9][0-9]*/[1-9][0-9]*\\.json"));
        assertThat(jdbc.queryForList("SELECT content_digest FROM config_versions", String.class))
                .allMatch(digest -> digest.matches("[a-f0-9]{64}"));

        // A project the caller cannot see stays concealed.
        alice.problem(alice.get("/api/v1/projects/" + otherProject() + "/config-versions?relativePath=.env"),
                404, "PROJECT_NOT_FOUND");
    }

    private Map<String, Object> keep() {
        return Map.of("op", "keep");
    }

    private Map<String, Object> set(Object value) {
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("op", "set");
        change.put("value", value);
        return change;
    }

    private Map<String, Object> delete() {
        return Map.of("op", "delete");
    }

    private Map<String, Object> secretSet(String secretVersionId) {
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("op", "set");
        change.put("secretVersionId", secretVersionId);
        return change;
    }

    private Map<String, Object> create(String relativePath, long baseVersion, Map<String, Object> fields,
                                       Map<String, Object> secrets) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("relativePath", relativePath);
        body.put("baseVersion", baseVersion);
        body.put("fields", fields);
        body.put("secrets", secrets);
        return body;
    }

    private void prepareFixtures(HttpBrowser admin) throws Exception {
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Config root', '/tmp/apphub-config-root', SHA2('/tmp/apphub-config-root', 256), ?)
                """, userId("admin"));
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Config root'", Long.class);
        long shared = insertProject(rootId, "Config project", "config-project");
        insertProject(rootId, "Other project", "other-config-project");
        grant(admin, shared, "alice", "MAINTAINER", List.of());
        grant(admin, shared, "bob", "MAINTAINER", List.of("SECRET_MANAGE"));
    }

    private void grant(HttpBrowser admin, long projectId, String username, String role, List<String> capabilities)
            throws Exception {
        String version = "\"" + jdbc.queryForObject("SELECT version FROM projects WHERE id = ?", Long.class,
                projectId) + "\"";
        HttpResponse<String> response = admin.json("PUT", "/api/v1/projects/" + projectId + "/members",
                Map.of("userId", Long.toString(userId(username)), "projectRole", role, "capabilities", capabilities),
                admin.csrf(), version);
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
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Config project'", Long.class);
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
