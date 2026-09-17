package dev.apphub.api.execution;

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
 * Task submission over real HTTP: an approved version is pinned, parameters are validated against the
 * registered schema, argv elements are bound individually, and no shell text can be injected.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JobSubmissionHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final String INJECTION = "prod; rm -rf / #";
    private static final Path CONFIGS = createDirectory("apphub-submit-configs");
    private static final Path SECRETS = createDirectory("apphub-submit-secrets");
    private static final String MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_submit_test")
            .withUsername("apphub_submit")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("apphub.configs.directory", CONFIGS::toString);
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
    void submissionPinsTheVersionAndBindsEachParameterToASingleArgvElement() throws Exception {
        HttpBrowser admin = admin();
        prepareFixtures(admin);
        long projectId = sharedProject();
        String commandPath = "/api/v1/projects/" + projectId + "/commands";
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long scriptId = scriptIdOf("dev");

        // A viewer has no run authority.
        alice.problem(alice.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptId, null, Map.of("profile", "prod", "port", 8080))),
                alice.csrf(), "submit-1", null), 403, "FORBIDDEN");

        HttpResponse<String> accepted = bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptId, null, Map.of("profile", INJECTION, "port", 8080))),
                bob.csrf(), "submit-1", null);
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        JsonNode task = bob.tree(accepted);
        assertThat(task.path("status").asText()).isEqualTo("QUEUED");
        long jobId = Long.parseLong(task.path("jobId").asText());

        Map<String, Object> stored = jdbc.queryForMap("""
                SELECT type, status, project_id, script_id, script_version_id, payload
                FROM execution_jobs WHERE id = ?
                """, jobId);
        assertThat(stored.get("type")).isEqualTo("COMMAND");
        assertThat(stored.get("script_version_id")).isNotNull();
        JsonNode payload = json.readTree((String) stored.get("payload"));
        assertThat(payload.path("executable").asText()).isEqualTo("node");
        // The injected value stays one argv element; it is never split into extra arguments.
        List<String> argv = new ArrayList<>();
        payload.path("argv").forEach(node -> argv.add(node.asText()));
        assertThat(argv).containsExactly("app.js", "--profile", INJECTION, "--port", "8080");
        assertThat(payload.path("argv")).hasSize(5);

        // Replaying the same key and body returns the original job instead of queueing a second one.
        HttpResponse<String> replay = bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptId, null, Map.of("profile", INJECTION, "port", 8080))),
                bob.csrf(), "submit-1", null);
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
        assertThat(bob.tree(replay).path("jobId").asText()).isEqualTo(Long.toString(jobId));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs", Integer.class)).isEqualTo(1);

        bob.problem(bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptId, null, Map.of("profile", "other", "port", 8080))),
                bob.csrf(), "submit-1", null), 409, "IDEMPOTENCY_KEY_REUSED");
        bob.problem(bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptId, null, Map.of("profile", "prod", "port", 8080))),
                bob.csrf(), null, null), 400, "INVALID_REQUEST");
    }

    @Test
    @Order(2)
    void parametersAndDefinitionsAreValidatedBeforeAnythingIsQueued() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProject();
        String commandPath = "/api/v1/projects/" + projectId + "/commands";
        long scriptId = scriptIdOf("dev");
        int before = jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs", Integer.class);

        bob.problem(bob.send("POST", commandPath, "application/json", json.writeValueAsString(
                execution(scriptId, null, Map.of("profile", "prod", "port", 8080, "shell", "rm -rf /"))),
                bob.csrf(), "bad-1", null), 400, "INVALID_PARAMETERS");
        bob.problem(bob.send("POST", commandPath, "application/json", json.writeValueAsString(
                execution(scriptId, null, Map.of("profile", "prod"))), bob.csrf(), "bad-2", null),
                400, "INVALID_PARAMETERS");
        bob.problem(bob.send("POST", commandPath, "application/json", json.writeValueAsString(
                execution(scriptId, null, Map.of("profile", "prod", "port", "not-a-number"))),
                bob.csrf(), "bad-3", null), 400, "INVALID_PARAMETERS");

        // Wrong kind, guarded category and unavailable scripts are refused.
        bob.problem(bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptIdOf("svc"), null, Map.of("profile", "prod", "port", 1))),
                bob.csrf(), "bad-4", null), 409, "SCRIPT_KIND_MISMATCH");
        bob.problem(bob.send("POST", "/api/v1/projects/" + projectId + "/runs", "application/json",
                json.writeValueAsString(execution(scriptId, null, Map.of("profile", "prod", "port", 1))),
                bob.csrf(), "bad-5", null), 409, "SCRIPT_KIND_MISMATCH");
        bob.problem(bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptIdOf("release"), null, Map.of("profile", "prod", "port", 1))),
                bob.csrf(), "bad-6", null), 409, "SCRIPT_CATEGORY_GUARDED");

        // A version that belongs to another script of the same project is never accepted.
        bob.problem(bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptId, Long.toString(versionIdOf("svc")),
                        Map.of("profile", "prod", "port", 1))), bob.csrf(), "bad-7", null),
                404, "SCRIPT_VERSION_NOT_FOUND");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs", Integer.class)).isEqualTo(before);

        // Disabling the script stops new submissions without touching already queued work.
        HttpBrowser admin = admin();
        String scriptPath = "/api/v1/projects/" + projectId + "/scripts/" + scriptId;
        String etag = "\"" + jdbc.queryForObject("SELECT version FROM project_scripts WHERE id = ?", Long.class,
                scriptId) + "\"";
        assertThat(admin.json("PUT", scriptPath, Map.of("enabled", false), admin.csrf(), etag).statusCode())
                .isEqualTo(200);
        bob.problem(bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptId, null, Map.of("profile", "prod", "port", 1))),
                bob.csrf(), "bad-8", null), 409, "SCRIPT_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs", Integer.class)).isEqualTo(before);

        // Re-enable it so the following steps start from an available script, as an operator would.
        String reenable = "\"" + jdbc.queryForObject("SELECT version FROM project_scripts WHERE id = ?", Long.class,
                scriptId) + "\"";
        assertThat(admin.json("PUT", scriptPath, Map.of("enabled", true), admin.csrf(), reenable).statusCode())
                .isEqualTo(200);
    }

    @Test
    @Order(3)
    void aPinnedVersionSurvivesLaterAppendsAndSecretBearingConfigsNeedSecretUse() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpBrowser carol = login("carol", USER_PASSWORD);
        long projectId = sharedProject();
        String commandPath = "/api/v1/projects/" + projectId + "/commands";
        long scriptId = scriptIdOf("dev");
        long pinned = versionIdOf("dev");

        HttpResponse<String> accepted = bob.send("POST", commandPath, "application/json",
                json.writeValueAsString(execution(scriptId, Long.toString(pinned), Map.of("profile", "prod", "port", 9))),
                bob.csrf(), "pin-1", null);
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        long jobId = Long.parseLong(bob.tree(accepted).path("jobId").asText());

        // Appending a newer version must not move the version the job pinned.
        String scriptPath = "/api/v1/projects/" + projectId + "/scripts/" + scriptId;
        String etag = "\"" + jdbc.queryForObject("SELECT version FROM project_scripts WHERE id = ?", Long.class,
                scriptId) + "\"";
        assertThat(admin.send("POST", scriptPath + "/versions", "application/json",
                json.writeValueAsString(definition("node", List.of("app.js", "--profile", "{profile}", "--port",
                        "{port}"), ".", "COMMAND", "GENERAL")), admin.csrf(), null, etag).statusCode())
                .isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT script_version_id FROM execution_jobs WHERE id = ?", Long.class, jobId))
                .isEqualTo(pinned);

        // A configuration that references secrets demands SECRET_USE in addition to the run role.
        assertThat(admin.json("PUT", "/api/v1/projects/" + projectId + "/secrets/TOKEN",
                Map.of("baseVersion", 0, "op", "set", "value", "token-value-2b7"), admin.csrf()).statusCode())
                .isEqualTo(200);
        String secretVersionId = jdbc.queryForObject("SELECT current_version_id FROM project_secrets LIMIT 1",
                Long.class).toString();
        HttpResponse<String> config = admin.json("POST", "/api/v1/projects/" + projectId + "/config-versions",
                Map.of("relativePath", ".env", "baseVersion", 0, "fields", Map.of("APP_PORT", set(8080)),
                        "secrets", Map.of("TOKEN", secretSet(secretVersionId))), admin.csrf());
        assertThat(config.statusCode()).as(config.body()).isEqualTo(201);
        String configVersionId = admin.tree(config).path("id").asText();

        bob.problem(bob.send("POST", commandPath, "application/json", json.writeValueAsString(
                executionWithConfig(scriptId, pinned, configVersionId, Map.of("profile", "prod", "port", 9))),
                bob.csrf(), "cfg-1", null), 403, "FORBIDDEN");
        assertThat(carol.send("POST", commandPath, "application/json", json.writeValueAsString(
                executionWithConfig(scriptId, pinned, configVersionId, Map.of("profile", "prod", "port", 9))),
                carol.csrf(), "cfg-2", null).statusCode()).isEqualTo(202);
        bob.problem(bob.send("POST", commandPath, "application/json", json.writeValueAsString(
                executionWithConfig(scriptId, pinned, "999999", Map.of("profile", "prod", "port", 9))),
                bob.csrf(), "cfg-3", null), 404, "CONFIG_VERSION_NOT_FOUND");
    }

    private Map<String, Object> execution(long scriptId, String versionId, Map<String, Object> parameters) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scriptId", Long.toString(scriptId));
        body.put("parameters", parameters);
        if (versionId != null) {
            body.put("scriptVersionId", versionId);
        }
        return body;
    }

    private Map<String, Object> executionWithConfig(long scriptId, long versionId, String configVersionId,
                                                    Map<String, Object> parameters) {
        Map<String, Object> body = execution(scriptId, Long.toString(versionId), parameters);
        body.put("configVersionId", configVersionId);
        return body;
    }

    private Map<String, Object> set(Object value) {
        return Map.of("op", "set", "value", value);
    }

    private Map<String, Object> secretSet(String secretVersionId) {
        return Map.of("op", "set", "secretVersionId", secretVersionId);
    }

    private void prepareFixtures(HttpBrowser admin) throws Exception {
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        createUser(admin, "carol", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Submit root', '/tmp/apphub-submit-root', SHA2('/tmp/apphub-submit-root', 256), ?)
                """, userId("admin"));
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Submit root'", Long.class);
        long shared = insertProject(rootId, "Submit project", "submit-project");
        grant(admin, shared, "alice", "VIEWER", List.of());
        grant(admin, shared, "bob", "OPERATOR", List.of());
        grant(admin, shared, "carol", "OPERATOR", List.of("SECRET_USE"));
        createScript(admin, shared, "dev", "COMMAND", "GENERAL");
        createScript(admin, shared, "svc", "SERVICE", "GENERAL");
        createScript(admin, shared, "release", "COMMAND", "DEPLOY");
    }

    private void createScript(HttpBrowser admin, long projectId, String name, String kind, String category)
            throws Exception {
        HttpResponse<String> response = admin.json("POST", "/api/v1/projects/" + projectId + "/scripts",
                Map.of("name", name, "displayName", name,
                        "definition", definition("node", List.of("app.js", "--profile", "{profile}", "--port",
                                "{port}"), ".", kind, category)), admin.csrf());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    }

    private Map<String, Object> definition(String executable, List<String> args, String cwd, String kind,
                                           String category) {
        return Map.of("executable", executable, "argsTemplate", args,
                "parameterSchema", Map.of("type", "object",
                        "properties", Map.of("profile", Map.of("type", "string", "maxLength", 64),
                                "port", Map.of("type", "integer", "minimum", 1, "maximum", 65535)),
                        "required", List.of("profile", "port"), "additionalProperties", false),
                "cwdRelativePath", cwd, "kind", kind, "sensitiveCategory", category, "timeoutSeconds", 60);
    }

    private void grant(HttpBrowser admin, long projectId, String username, String role, List<String> capabilities)
            throws Exception {
        String version = "\"" + jdbc.queryForObject("SELECT version FROM projects WHERE id = ?", Long.class,
                projectId) + "\"";
        assertThat(admin.json("PUT", "/api/v1/projects/" + projectId + "/members",
                Map.of("userId", Long.toString(userId(username)), "projectRole", role, "capabilities", capabilities),
                admin.csrf(), version).statusCode()).isEqualTo(200);
    }

    private long insertProject(long rootId, String name, String relativePath) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, ?, ?, SHA2(?, 256))
                """, rootId, name, relativePath, relativePath);
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Submit project'", Long.class);
    }

    private long scriptIdOf(String name) {
        return jdbc.queryForObject("SELECT id FROM project_scripts WHERE name = ?", Long.class, name);
    }

    private long versionIdOf(String name) {
        return jdbc.queryForObject("""
                SELECT v.id FROM script_versions v JOIN project_scripts s ON s.id = v.script_id WHERE s.name = ?
                """, Long.class, name);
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
