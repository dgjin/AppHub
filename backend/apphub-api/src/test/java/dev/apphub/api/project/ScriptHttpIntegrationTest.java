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
import org.springframework.dao.DataAccessException;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Script identities and immutable versions over real HTTP and MySQL: administrator-only registration,
 * unsafe definition rejection, append-only versions with pinned heads, role separation and archival.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ScriptHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_script_test")
            .withUsername("apphub_script")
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
    void onlyAdminsMayRegisterAndUnsafeDefinitionsAreRejected() throws Exception {
        HttpBrowser admin = admin();
        long projectId = prepareProject(admin);
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        String path = "/api/v1/projects/" + projectId + "/scripts";

        alice.problem(alice.json("POST", path, createBody("reader-script", definition("node", List.of("app.js"), ".")),
                alice.csrf()), 403, "FORBIDDEN");
        bob.problem(bob.json("POST", path, createBody("maintainer-script", definition("node", List.of("app.js"), ".")),
                bob.csrf()), 403, "FORBIDDEN");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_scripts", Integer.class)).isZero();

        // A shell executable, inline secret literals and escaping paths are all refused.
        admin.problem(admin.json("POST", path, createBody("shell", definition("sh -c", List.of("id"), ".")),
                admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path, createBody("secret", definition("node",
                List.of("API_TOKEN=s3cr3t"), ".")), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path, createBody("env", definition("node", List.of("PORT=8080"), ".")),
                admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path, createBody("password-flag", definition("node",
                List.of("--password=hunter2"), ".")), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path, createBody("absolute",
                definition("node", List.of("app.js"), "/etc")), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path, createBody("traversal",
                definition("node", List.of("app.js"), "../..")), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path,
                invalidBody("bad-kind", "SHELL", Map.of(), List.of(), false), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path,
                invalidBody("bad-schema", "COMMAND", Map.of(), List.of("undeclared"), false), admin.csrf()),
                400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path,
                invalidBody("open-schema", "COMMAND", Map.of(), List.of(), true), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", path,
                invalidBody("parameter", "COMMAND", Map.of("opaque", Map.of("type", "object")), List.of(), false),
                admin.csrf()), 400, "INVALID_REQUEST");

        // Arguments are stored as literal argv entries: shell metacharacters and variables stay unexpanded.
        HttpResponse<String> literal = admin.json("POST", path, createBody("literal-args",
                definition("node", List.of("app.js", "--label", "a;b", "$HOME"), ".")), admin.csrf());
        assertThat(literal.statusCode()).as(literal.body()).isEqualTo(201);
        assertThat(admin.tree(literal).path("displayCommand").asText())
                .isEqualTo("node app.js --label a;b $HOME");
        assertThat(jdbc.queryForObject("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(args_template, '$[2]')) FROM script_versions
                WHERE script_id = ?
                """, String.class, scriptId("literal-args"))).isEqualTo("a;b");

        HttpResponse<String> created = admin.json("POST", path,
                createBody("deploy-app", definition("node", List.of("app.js", "--port", "8080"), "src")), admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode script = admin.tree(created);
        assertThat(script.path("name").asText()).isEqualTo("deploy-app");
        assertThat(script.path("enabled").asBoolean()).isTrue();
        assertThat(script.path("archived").asBoolean()).isFalse();
        assertThat(script.path("displayCommand").asText()).isEqualTo("node app.js --port 8080");
        assertThat(script.path("version").asLong()).isEqualTo(1);
        assertThat(script.path("currentVersionId").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(created.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"1\"");

        // The first version is pinned in the same transaction and its digest is exposed with the prefix.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM script_versions WHERE script_id = ?", Integer.class,
                Long.parseLong(script.path("id").asText()))).isEqualTo(1);
        JsonNode version = admin.tree(admin.get(path + "/" + script.path("id").asText() + "/versions"));
        assertThat(version.path("items").get(0).path("versionNo").asInt()).isEqualTo(1);
        assertThat(version.path("items").get(0).path("manifestDigest").asText()).matches("sha256:[a-f0-9]{64}");
        assertThat(version.path("items").get(0).path("definition").path("cwdRelativePath").asText()).isEqualTo("src");

        admin.problem(admin.json("POST", path,
                createBody("deploy-app", definition("node", List.of("other.js"), ".")), admin.csrf()),
                409, "SCRIPT_EXISTS");
    }

    @Test
    @Order(2)
    void versionsAreAppendOnlyPinnedAndImmutable() throws Exception {
        HttpBrowser admin = admin();
        long projectId = sharedProject();
        long scriptId = scriptId("deploy-app");
        String path = "/api/v1/projects/" + projectId + "/scripts/" + scriptId;

        long firstVersionId = jdbc.queryForObject("SELECT id FROM script_versions WHERE script_id = ? AND version_no = 1",
                Long.class, scriptId);
        HttpResponse<String> appended = admin.send("POST", path + "/versions", "application/json",
                json.writeValueAsString(definition("node", List.of("app.js", "--port", "9090"), "src")),
                admin.csrf(), null, "\"1\"");
        assertThat(appended.statusCode()).as(appended.body()).isEqualTo(201);
        JsonNode newVersion = admin.tree(appended);
        assertThat(newVersion.path("versionNo").asInt()).isEqualTo(2);
        assertThat(appended.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"2\"");

        // The head moves to the new version; the earlier version is untouched and still readable.
        JsonNode script = admin.tree(admin.get(path));
        assertThat(script.path("version").asLong()).isEqualTo(2);
        assertThat(script.path("currentVersionId").asText()).isEqualTo(newVersion.path("id").asText());
        assertThat(script.path("displayCommand").asText()).isEqualTo("node app.js --port 9090");
        JsonNode original = admin.tree(admin.get(path + "/versions/" + firstVersionId));
        assertThat(original.path("versionNo").asInt()).isEqualTo(1);
        assertThat(original.path("definition").path("argsTemplate").get(1).asText()).isEqualTo("--port");
        assertThat(original.path("definition").path("argsTemplate").get(2).asText()).isEqualTo("8080");

        // The database itself refuses to rewrite or remove any version, even with unchanged values.
        assertThatThrownBy(() -> jdbc.update("UPDATE script_versions SET storage_key = 'rewritten' WHERE id = ?",
                firstVersionId)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE script_versions SET storage_key = storage_key WHERE id = ?",
                firstVersionId)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM script_versions WHERE id = ?", firstVersionId))
                .isInstanceOf(DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM script_versions WHERE script_id = ?", Integer.class,
                scriptId)).isEqualTo(2);

        // A stale precondition cannot append, and versions of another script are concealed.
        admin.problem(admin.send("POST", path + "/versions", "application/json",
                json.writeValueAsString(definition("node", List.of("app.js"), "src")), admin.csrf(), null, "\"1\""),
                412, "PRECONDITION_FAILED");
        admin.problem(admin.get(path + "/versions/999999"), 404, "SCRIPT_VERSION_NOT_FOUND");
    }

    @Test
    @Order(3)
    void metadataRolesAndArchiveRulesAreEnforced() throws Exception {
        HttpBrowser admin = admin();
        long projectId = sharedProject();
        long scriptId = scriptId("deploy-app");
        String path = "/api/v1/projects/" + projectId + "/scripts/" + scriptId;
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);

        // A reader may not edit; a maintainer may rename the display label only.
        alice.problem(alice.json("PUT", path, Map.of("displayName", "Nope"), alice.csrf(), "\"2\""),
                403, "FORBIDDEN");
        HttpResponse<String> renamed = bob.json("PUT", path, Map.of("displayName", "Deploy pipeline"),
                bob.csrf(), "\"2\"");
        assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
        assertThat(bob.tree(renamed).path("displayName").asText()).isEqualTo("Deploy pipeline");
        assertThat(bob.tree(renamed).path("version").asLong()).isEqualTo(3);
        bob.problem(bob.json("PUT", path, Map.of("enabled", false), bob.csrf(), "\"3\""), 403, "FORBIDDEN");
        bob.problem(bob.json("PUT", path, Map.of("name", "other-name"), bob.csrf(), "\"3\""), 403, "FORBIDDEN");

        // An administrator may change the stable name and the enabled flag, and the version advances.
        HttpResponse<String> disabled = admin.json("PUT", path, Map.of("enabled", false), admin.csrf(), "\"3\"");
        assertThat(disabled.statusCode()).as(disabled.body()).isEqualTo(200);
        assertThat(admin.tree(disabled).path("enabled").asBoolean()).isFalse();
        assertThat(admin.tree(disabled).path("version").asLong()).isEqualTo(4);
        admin.problem(admin.json("PUT", path, Map.of("enabled", true), admin.csrf(), "\"3\""),
                412, "PRECONDITION_FAILED");

        // Archival needs the administrator role and a current precondition.
        bob.problem(bob.send("DELETE", path, null, "", bob.csrf(), null, "\"4\""), 403, "FORBIDDEN");
        admin.problem(admin.send("DELETE", path, null, "", admin.csrf(), null, "\"9\""),
                412, "PRECONDITION_FAILED");

        // An in-flight job blocks archival until it is gone.
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, script_id, script_version_id, type, status,
                    payload, requested_by, idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, ?, ?, ?, 'COMMAND', 'QUEUED', '{}', ?, ?, 'job-key-1', SHA2('h', 256), 'trace-1',
                    CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), scriptId,
                jdbc.queryForObject("SELECT id FROM script_versions WHERE script_id = ? AND version_no = 2",
                        Long.class, scriptId),
                adminId(), "project:" + projectId);
        admin.problem(admin.send("DELETE", path, null, "", admin.csrf(), null, "\"4\""), 409, "SCRIPT_BUSY");
        jdbc.update("DELETE FROM execution_jobs WHERE idempotency_key = 'job-key-1'");

        HttpResponse<String> archived = admin.send("DELETE", path, null, "", admin.csrf(), null, "\"4\"");
        assertThat(archived.statusCode()).as(archived.body()).isEqualTo(204);
        JsonNode afterArchive = admin.tree(admin.get(path));
        assertThat(afterArchive.path("archived").asBoolean()).isTrue();
        assertThat(afterArchive.path("enabled").asBoolean()).isFalse();
        assertThat(admin.tree(admin.get(path + "/versions")).path("total").asLong()).isEqualTo(2);
        admin.problem(admin.json("PUT", path, Map.of("enabled", true), admin.csrf(), "\"5\""),
                409, "SCRIPT_NOT_ENABLEABLE");
    }

    @Test
    @Order(4)
    void scriptReadsAreScopedAndConcealed() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        long projectId = sharedProject();
        long scriptId = scriptId("deploy-app");

        assertThat(alice.get("/api/v1/projects/" + projectId + "/scripts").statusCode()).isEqualTo(200);
        JsonNode visible = alice.tree(alice.get("/api/v1/projects/" + projectId + "/scripts"));
        // Both registered scripts remain readable by a viewer; archival keeps them instead of deleting them.
        assertThat(visible.path("total").asLong()).isEqualTo(2);
        assertThat(visible.path("items").get(0).path("name").asText()).isEqualTo("deploy-app");
        assertThat(visible.path("items").get(0).path("archived").asBoolean()).isTrue();
        assertThat(visible.path("items").get(1).path("name").asText()).isEqualTo("literal-args");

        long invisible = invisibleProject();
        alice.problem(alice.get("/api/v1/projects/" + invisible + "/scripts"), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get("/api/v1/projects/" + invisible + "/scripts/1"), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get("/api/v1/projects/" + invisible + "/scripts/1/versions"), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get("/api/v1/projects/" + projectId + "/scripts/999999"), 404, "SCRIPT_NOT_FOUND");
    }

    private Map<String, Object> definition(String executable, List<String> args, String cwd) {
        return Map.of("executable", executable, "argsTemplate", args,
                "parameterSchema", Map.of("type", "object",
                        "properties", Map.of("profile", Map.of("type", "string", "maxLength", 64)),
                        "required", List.of("profile"), "additionalProperties", false),
                "cwdRelativePath", cwd, "kind", "COMMAND", "sensitiveCategory", "GENERAL", "timeoutSeconds", 60);
    }

    private Map<String, Object> createBody(String name, Map<String, Object> definition) {
        return Map.of("name", name, "displayName", "Display " + name, "definition", definition);
    }

    private Map<String, Object> invalidBody(String name, String kind, Map<String, Object> properties,
                                            List<String> required, boolean additionalProperties) {
        return Map.of("name", name, "displayName", "Bad " + name,
                "definition", Map.of("executable", "node", "argsTemplate", List.of("app.js"),
                        "parameterSchema", Map.of("type", "object", "properties", properties,
                                "required", required, "additionalProperties", additionalProperties),
                        "cwdRelativePath", ".", "kind", kind, "sensitiveCategory", "GENERAL",
                        "timeoutSeconds", 60));
    }

    private long prepareProject(HttpBrowser admin) throws Exception {
        assertThat(createUser(admin, "alice", "USER")).isPositive();
        assertThat(createUser(admin, "bob", "USER")).isPositive();
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Script root', '/tmp/apphub-script-root', SHA2('/tmp/apphub-script-root', 256), ?)
                """, adminId());
        long rootId = rootId();
        long shared = insertProject(rootId, "Script project", "script-project");
        long hidden = insertProject(rootId, "Hidden project", "hidden-project");
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'VIEWER')",
                shared, userId("alice"));
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'MAINTAINER')",
                shared, userId("bob"));
        assertThat(hidden).isPositive();
        return shared;
    }

    private long sharedProject() {
        return projectId("Script project");
    }

    private long invisibleProject() {
        return projectId("Hidden project");
    }

    private long scriptId(String name) {
        return jdbc.queryForObject("SELECT id FROM project_scripts WHERE name = ?", Long.class, name);
    }

    private long projectId(String name) {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
    }

    private long rootId() {
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Script root'", Long.class);
    }

    private long adminId() {
        return userId("admin");
    }

    private long userId(String username) {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = ?", Long.class, username);
    }

    private long insertProject(long rootId, String name, String relativePath) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, ?, ?, SHA2(?, 256))
                """, rootId, name, relativePath, relativePath);
        return projectId(name);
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
