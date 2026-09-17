package dev.apphub.api.file;

import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.URLEncoder;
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
 * The ordinary-file boundary over real HTTP: registered-root anchoring, refusal of every secret alias, refusal
 * of link escapes, and precondition-guarded atomic replacement.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ControlledFileHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path BASE = prepareTree();
    private static final Path PROJECT = BASE.resolve("app-one");
    private static final String README = "# Read me\nAn ordinary document.\n";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_file_test")
            .withUsername("apphub_file")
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

    /** Builds a real project tree, an outside tree, and the alias files that must never be served. */
    private static Path prepareTree() {
        try {
            Path base = Files.createTempDirectory("apphub-file-base").toRealPath();
            Path project = Files.createDirectories(base.resolve("app-one/config"));
            Files.createDirectories(base.resolve("app-one/keys"));
            Files.writeString(base.resolve("app-one/README.md"), README);
            Files.writeString(base.resolve("app-one/config/app.yml"), "name: app-one\nport: 8080\n");
            Files.writeString(base.resolve("app-one/.env"), "API_TOKEN=super-secret-value\n");
            Files.writeString(base.resolve("app-one/keys/server.pem"), "-----BEGIN PRIVATE KEY-----\nMIIB\n");
            Files.writeString(base.resolve("app-one/notes-secret.md"), "password: hunter2\n");
            Files.write(base.resolve("app-one/binary.bin"), new byte[] {0, 1, 2, (byte) 0xC3, 0x28});
            Files.writeString(base.resolve("app-one/large.txt"), "a".repeat(1_048_577));
            Path outside = Files.createDirectories(base.resolve("outside"));
            Files.writeString(outside.resolve("secret.txt"), "outside secret\n");
            Files.writeString(outside.resolve("target.md"), "hard link target\n");
            Files.createSymbolicLink(base.resolve("app-one/link-outside"), outside.resolve("secret.txt"));
            Files.createSymbolicLink(base.resolve("app-one/subdir-link"), outside);
            Files.createLink(base.resolve("app-one/hardlink.md"), outside.resolve("target.md"));
            Files.createDirectories(base.resolve("hidden-project"));
            return base;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare the file tree", failure);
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
    void secretAliasesAndInvalidPathsAreRefusedForEveryone() throws Exception {
        HttpBrowser admin = admin();
        prepareFixtures(admin);
        HttpBrowser alice = login("alice", USER_PASSWORD);
        String path = files(sharedProject());

        HttpResponse<String> readme = alice.get(path + "?relativePath=README.md");
        assertThat(readme.statusCode()).as(readme.body()).isEqualTo(200);
        JsonNode file = alice.tree(readme);
        assertThat(file.path("content").asText()).isEqualTo(README);
        assertThat(file.path("editable").asBoolean()).isTrue();
        assertThat(file.path("etag").asText()).matches("^\"[A-Za-z0-9._:-]{1,128}\"$");
        assertThat(readme.headers().firstValue("ETag").orElseThrow()).isEqualTo(file.path("etag").asText());

        for (String secret : List.of(".env", ".env.local", "keys/server.pem", "notes-secret.md")) {
            alice.problem(alice.get(path + "?relativePath=" + encode(secret)), 403, "SECRET_PATH_FORBIDDEN", README);
            // The administrator flag is not an override for the ordinary-file boundary either.
            admin.problem(admin.get(path + "?relativePath=" + encode(secret)), 403, "SECRET_PATH_FORBIDDEN", README);
        }
        alice.problem(alice.get(path + "?relativePath=binary.bin"), 403, "SECRET_PATH_FORBIDDEN");
        alice.problem(alice.get(path + "?relativePath=large.txt"), 413, "CONTENT_TOO_LARGE");
        alice.problem(alice.get(path + "?relativePath=absent.md"), 404, "FILE_NOT_FOUND");

        // Absolute paths, traversal and an unknown reveal parameter are all client errors.
        alice.problem(alice.get(path + "?relativePath=" + encode("/etc/passwd")), 400, "INVALID_PATH");
        alice.problem(alice.get(path + "?relativePath=" + encode("../outside/secret.txt")), 400, "INVALID_PATH");
        alice.problem(alice.get(path + "?relativePath=README.md&reveal=true"), 400, "INVALID_REQUEST");
        alice.problem(alice.get(path + "?relativePath=README.md&relativePath=README.md"), 400, "INVALID_PATH");

        // A project the caller cannot see stays concealed.
        alice.problem(alice.get(files(hiddenProject()) + "?relativePath=README.md"), 404, "PROJECT_NOT_FOUND");
    }

    @Test
    @Order(2)
    void linkEscapesAreRefused() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        String path = files(sharedProject());
        alice.problem(alice.get(path + "?relativePath=link-outside"), 403, "SECRET_PATH_FORBIDDEN",
                "outside secret");
        alice.problem(alice.get(path + "?relativePath=hardlink.md"), 403, "SECRET_PATH_FORBIDDEN",
                "hard link target");
        alice.problem(alice.get(path + "?relativePath=subdir-link/secret.txt"), 403, "SECRET_PATH_FORBIDDEN",
                "outside secret");
        alice.problem(alice.get(path + "?relativePath=subdir-link/target.md"), 403, "SECRET_PATH_FORBIDDEN",
                "hard link target");
    }

    @Test
    @Order(3)
    void writesNeedAPreconditionAndReplaceAtomicallyWithoutLeakingSecrets() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProject();
        String path = files(projectId);
        String etag = bob.tree(bob.get(path + "?relativePath=README.md")).path("etag").asText();

        alice.problem(alice.json("PUT", path, Map.of("relativePath", "README.md", "content", "reader edit"),
                alice.csrf(), etag), 403, "FORBIDDEN");
        bob.problem(bob.json("PUT", path, Map.of("relativePath", "README.md", "content", "no precondition"),
                bob.csrf()), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, Map.of("relativePath", "README.md", "content", "stale draft"),
                bob.csrf(), "\"deadbeef\""), 412, "PRECONDITION_FAILED");
        assertThat(Files.readString(PROJECT.resolve("README.md"))).isEqualTo(README);

        // Secret destinations and secret-looking bodies are refused, and the original stays untouched.
        bob.problem(bob.json("PUT", path, Map.of("relativePath", ".env", "content", "API_TOKEN=other"),
                bob.csrf(), etag), 403, "SECRET_PATH_FORBIDDEN");
        bob.problem(bob.json("PUT", path, Map.of("relativePath", "README.md",
                "content", "-----BEGIN PRIVATE KEY-----\nMIIB\n"), bob.csrf(), etag),
                403, "SECRET_PATH_FORBIDDEN");
        bob.problem(bob.json("PUT", path, Map.of("relativePath", "README.md",
                "content", "API_KEY=abc123\n"), bob.csrf(), etag), 403, "SECRET_PATH_FORBIDDEN");
        bob.problem(bob.json("PUT", path, Map.of("relativePath", "../outside/target.md", "content", "escape"),
                bob.csrf(), etag), 400, "INVALID_PATH");
        assertThat(Files.readString(PROJECT.resolve(".env"))).isEqualTo("API_TOKEN=super-secret-value\n");
        assertThat(Files.readString(PROJECT.resolve("README.md"))).isEqualTo(README);

        String updated = "# Read me\nEdited by the maintainer.\n";
        HttpResponse<String> written = bob.json("PUT", path, Map.of("relativePath", "README.md", "content", updated),
                bob.csrf(), etag);
        assertThat(written.statusCode()).as(written.body()).isEqualTo(200);
        JsonNode saved = bob.tree(written);
        assertThat(saved.path("content").asText()).isEqualTo(updated);
        assertThat(saved.path("etag").asText()).isNotEqualTo(etag);
        assertThat(Files.readString(PROJECT.resolve("README.md"))).isEqualTo(updated);
        // The previous ETag no longer matches, so a second writer cannot clobber the new content.
        bob.problem(bob.json("PUT", path, Map.of("relativePath", "README.md", "content", "clobber"),
                bob.csrf(), etag), 412, "PRECONDITION_FAILED");
        assertThat(Files.readString(PROJECT.resolve("README.md"))).isEqualTo(updated);

        // Atomic replacement leaves no temporary files behind, on success or on failure.
        try (var entries = Files.list(PROJECT)) {
            assertThat(entries.map(entry -> entry.getFileName().toString()))
                    .noneMatch(name -> name.startsWith(".apphub-write-"));
        }
        assertThat(admin.get(path + "?relativePath=README.md").statusCode()).isEqualTo(200);
    }

    private String files(long projectId) {
        return "/api/v1/projects/" + projectId + "/files";
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private void prepareFixtures(HttpBrowser admin) throws Exception {
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('File root', ?, SHA2(?, 256), ?)
                """, BASE.toString(), BASE.toString(), userId("admin"));
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'File root'", Long.class);
        long shared = insertProject(rootId, "App One", "app-one");
        insertProject(rootId, "Hidden project", "hidden-project");
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'VIEWER')",
                shared, userId("alice"));
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'MAINTAINER')",
                shared, userId("bob"));
        Files.createDirectories(PROJECT);
    }

    private long insertProject(long rootId, String name, String relativePath) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, ?, ?, SHA2(?, 256))
                """, rootId, name, relativePath, relativePath);
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'App One'", Long.class);
    }

    private long hiddenProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Hidden project'", Long.class);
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
