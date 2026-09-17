package dev.apphub.api.project;

import dev.apphub.apitest.HttpBrowser;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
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
 * The deployment target registry over real HTTP and MySQL: a maintainer-only controlled collection that
 * accepts only approved same-project DEPLOY script versions, refuses free-form commands, display labels
 * and the reserved container driver, guards concurrent edits with the project registry version, and never
 * removes an active or historically referenced target implicitly.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TargetRegistryHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_target_test")
            .withUsername("apphub_target")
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
    void freeFormCommandsUnsupportedDriversAndUnapprovedReferencesAreRefused() throws Exception {
        prepareFixture();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpBrowser carol = login("carol", USER_PASSWORD);
        long projectId = sharedProjectId();
        String path = "/api/v1/projects/" + projectId + "/targets";
        String build = versionId("deploy-build");
        String start = versionId("deploy-start");

        // Members read the registry; an outsider cannot tell the project from a missing one.
        HttpResponse<String> initial = alice.get(path);
        assertThat(initial.statusCode()).as(initial.body()).isEqualTo(200);
        assertThat(initial.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"0\"");
        JsonNode empty = alice.tree(initial);
        assertThat(empty.path("items").size()).isZero();
        assertThat(empty.path("version").asLong()).isZero();
        carol.problem(carol.get(path), 404, "PROJECT_NOT_FOUND");
        carol.problem(carol.json("PUT", path, body(item("DEVELOPMENT", build, start)), carol.csrf(), "\"0\""),
                404, "PROJECT_NOT_FOUND");

        // Only a maintainer may replace the registry.
        alice.problem(alice.json("PUT", path, body(item("DEVELOPMENT", build, start)), alice.csrf(), "\"0\""),
                403, "FORBIDDEN");

        // A missing, malformed or stale precondition never reaches the registry.
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", build, start)), bob.csrf()),
                400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", build, start)), bob.csrf(), "not-a-tag"),
                400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", build, start)), bob.csrf(), "\"9\""),
                412, "PRECONDITION_FAILED");

        // Free-form command text and undeclared keys are refused, so no raw command can reach a target.
        Map<String, Object> buildCommand = item("DEVELOPMENT", build, start);
        buildCommand.put("buildCommand", "npm run build");
        bob.problem(bob.json("PUT", path, body(buildCommand), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        Map<String, Object> startCommand = item("DEVELOPMENT", build, start);
        startCommand.put("startCommand", "node server.js");
        bob.problem(bob.json("PUT", path, body(startCommand), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        Map<String, Object> extended = new HashMap<>(body(item("DEVELOPMENT", build, start)));
        extended.put("driver", "LOCAL_PROCESS");
        bob.problem(bob.json("PUT", path, extended, bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");

        // Display labels and unknown or reserved driver values never travel the wire as environments.
        bob.problem(bob.json("PUT", path, body(item("dev", build, start)), bob.csrf(), "\"0\""),
                400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item("PROD", build, start)), bob.csrf(), "\"0\""),
                400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "CONTAINER", build, start, "dist", 8080,
                "/health", 30)), bob.csrf(), "\"0\""), 400, "UNSUPPORTED_DRIVER");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "DOCKER", build, start, "dist", 8080,
                "/health", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");

        // Each environment appears at most once and a registry holds at most three targets.
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", build, start), item("DEVELOPMENT", build, start)),
                bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", build, start), item("STAGING", build, start),
                item("PRODUCTION", build, start), item("STAGING", build, start)), bob.csrf(), "\"0\""),
                400, "INVALID_REQUEST");

        // Field-level bounds are enforced before persistence.
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 0,
                "/health", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 65536,
                "/health", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 8080,
                "health", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 8080,
                "//health", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "../dist", 8080,
                "/health", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "/dist", 8080,
                "/health", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 8080,
                "/health", 301)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        // The path registration applies exactly the probe's rule: whitespace, control bytes, a query, a
        // fragment or a backslash can never be stored, because the probe would never attempt such a path.
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 8080,
                "/health path", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 8080,
                "/health\t", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 8080,
                "/health\u0001", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 8080,
                "/health?probe=1", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(bob.json("PUT", path, body(item(null, "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist", 8080,
                "/health#frag", 30)), bob.csrf(), "\"0\""), 400, "INVALID_REQUEST");

        // Only approved same-project DEPLOY versions of the right kind may be pinned.
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", versionId("general-command"), start)),
                bob.csrf(), "\"0\""), 409, "SCRIPT_CATEGORY_FORBIDDEN");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", versionId("disabled-build"), start)),
                bob.csrf(), "\"0\""), 409, "SCRIPT_UNAVAILABLE");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", versionId("archived-build"), start)),
                bob.csrf(), "\"0\""), 409, "SCRIPT_UNAVAILABLE");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", start, start)), bob.csrf(), "\"0\""),
                409, "SCRIPT_KIND_MISMATCH");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", build, build)), bob.csrf(), "\"0\""),
                409, "SCRIPT_KIND_MISMATCH");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", versionId("foreign-build"), start)),
                bob.csrf(), "\"0\""), 404, "SCRIPT_VERSION_NOT_FOUND");
        bob.problem(bob.json("PUT", path, body(item("DEVELOPMENT", "999999", start)), bob.csrf(), "\"0\""),
                404, "SCRIPT_VERSION_NOT_FOUND");

        // Nothing above was persisted.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deployment_targets WHERE project_id = ?",
                Integer.class, projectId)).isZero();

        // The accepted registry pins the approved versions, exposes per-target tags and stays UNKNOWN-health.
        HttpResponse<String> saved = bob.json("PUT", path,
                body(item("STAGING", build, start), item("DEVELOPMENT", build, start)), bob.csrf(), "\"0\"");
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        assertThat(saved.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"1\"");
        JsonNode registry = bob.tree(saved);
        assertThat(registry.path("version").asLong()).isEqualTo(1);
        JsonNode items = registry.path("items");
        assertThat(items.size()).isEqualTo(2);
        // Ordered by environment even though the request listed staging first.
        assertThat(items.get(0).path("environment").asText()).isEqualTo("DEVELOPMENT");
        assertThat(items.get(1).path("environment").asText()).isEqualTo("STAGING");
        JsonNode development = items.get(0);
        assertThat(development.path("id").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(development.path("projectId").asText()).isEqualTo(Long.toString(projectId));
        assertThat(development.path("driver").asText()).isEqualTo("LOCAL_PROCESS");
        assertThat(development.path("buildScriptVersionId").asText()).isEqualTo(build);
        assertThat(development.path("startScriptVersionId").asText()).isEqualTo(start);
        assertThat(development.path("artifactPath").asText()).isEqualTo("dist");
        assertThat(development.path("port").asInt()).isEqualTo(8080);
        assertThat(development.path("healthPath").asText()).isEqualTo("/health");
        assertThat(development.path("healthTimeoutSeconds").asInt()).isEqualTo(30);
        assertThat(development.path("version").asLong()).isZero();
        assertThat(development.path("etag").asText()).isEqualTo("\"0\"");
        assertThat(development.path("activeReleaseId").isNull()).isTrue();
        assertThat(development.path("health").path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(development.path("health").path("checkedAt").isNull()).isTrue();
        assertThat(development.path("health").path("latencyMs").isNull()).isTrue();
        assertThat(development.path("health").path("errorCode").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deployment_targets WHERE project_id = ?",
                Integer.class, projectId)).isEqualTo(2);
    }

    @Test
    @Order(2)
    void theRegistryTagGuardsConcurrentEditsAndProtectedTargetsCannotBeRemoved() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProjectId();
        String path = "/api/v1/projects/" + projectId + "/targets";
        String build = versionId("deploy-build");
        String start = versionId("deploy-start");
        JsonNode registry = bob.tree(bob.get(path));
        assertThat(registry.path("version").asLong()).isEqualTo(1);
        long developmentId = targetId(registry, "DEVELOPMENT");
        long stagingId = targetId(registry, "STAGING");

        // Updating a target keeps its identity and advances only that target's version.
        Map<String, Object> development = item(Long.toString(developmentId), "DEVELOPMENT", "LOCAL_PROCESS",
                build, start, "dist", 9090, "/healthz", 45);
        Map<String, Object> staging = item(Long.toString(stagingId), "STAGING", "LOCAL_PROCESS",
                build, start, "build", 7070, "/status", 20);
        HttpResponse<String> saved = bob.json("PUT", path, body(development, staging), bob.csrf(), "\"1\"");
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        JsonNode updated = bob.tree(saved);
        assertThat(updated.path("version").asLong()).isEqualTo(2);
        JsonNode updatedDevelopment = updated.path("items").get(0);
        assertThat(updatedDevelopment.path("id").asText()).isEqualTo(Long.toString(developmentId));
        assertThat(updatedDevelopment.path("port").asInt()).isEqualTo(9090);
        assertThat(updatedDevelopment.path("healthPath").asText()).isEqualTo("/healthz");
        assertThat(updatedDevelopment.path("healthTimeoutSeconds").asInt()).isEqualTo(45);
        assertThat(updatedDevelopment.path("version").asLong()).isEqualTo(1);
        assertThat(updatedDevelopment.path("etag").asText()).isEqualTo("\"1\"");
        JsonNode updatedStaging = updated.path("items").get(1);
        assertThat(updatedStaging.path("id").asText()).isEqualTo(Long.toString(stagingId));
        assertThat(updatedStaging.path("version").asLong()).isEqualTo(1);
        assertThat(updatedStaging.path("etag").asText()).isEqualTo("\"1\"");

        // The tag of the previous registry state is stale now.
        bob.problem(bob.json("PUT", path, body(development, staging), bob.csrf(), "\"1\""),
                412, "PRECONDITION_FAILED");

        // An unknown identity is never invented or adopted from abroad, and identity is immutable.
        bob.problem(bob.json("PUT", path, body(item("999999", "DEVELOPMENT", "LOCAL_PROCESS", build, start, "dist",
                8080, "/health", 30)), bob.csrf(), "\"2\""), 404, "TARGET_NOT_FOUND");
        bob.problem(bob.json("PUT", path, body(item(Long.toString(developmentId), "STAGING", "LOCAL_PROCESS", build,
                start, "dist", 8080, "/health", 30)), bob.csrf(), "\"2\""), 409, "STATE_CONFLICT");

        // Active work and historical references both protect a target from removal.
        long historyJob = insertHealthCheckJob(projectId, stagingId, "history-check");
        long activeJob = insertHealthCheckJob(projectId, developmentId, "active-check");
        jdbc.update("UPDATE deployment_targets SET active_job_id = ? WHERE id = ?", activeJob, developmentId);
        bob.problem(bob.json("PUT", path, body(development), bob.csrf(), "\"2\""), 409, "TARGET_IN_USE");
        bob.problem(bob.json("PUT", path, body(staging), bob.csrf(), "\"2\""), 409, "TARGET_IN_USE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deployment_targets WHERE project_id = ?",
                Integer.class, projectId)).isEqualTo(2);

        // Once the work is gone the removal succeeds, is audited, and leaves the kept target alone.
        jdbc.update("UPDATE deployment_targets SET active_job_id = NULL WHERE id = ?", developmentId);
        jdbc.update("DELETE FROM execution_jobs WHERE id IN (?, ?)", activeJob, historyJob);
        HttpResponse<String> removed = bob.json("PUT", path, body(development), bob.csrf(), "\"2\"");
        assertThat(removed.statusCode()).as(removed.body()).isEqualTo(200);
        JsonNode shrunk = bob.tree(removed);
        assertThat(shrunk.path("version").asLong()).isEqualTo(3);
        assertThat(shrunk.path("items").size()).isEqualTo(1);
        assertThat(shrunk.path("items").get(0).path("id").asText()).isEqualTo(Long.toString(developmentId));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE project_id = ? AND action = 'TARGET_DELETE'",
                Integer.class, projectId)).isEqualTo(1);
    }

    @Test
    @Order(3)
    void theLastTargetCanBeRemovedWithoutStoppingAnythingImplicitly() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProjectId();
        String path = "/api/v1/projects/" + projectId + "/targets";
        JsonNode registry = bob.tree(bob.get(path));
        assertThat(registry.path("version").asLong()).isEqualTo(3);

        HttpResponse<String> emptied = bob.json("PUT", path, body(), bob.csrf(), "\"3\"");
        assertThat(emptied.statusCode()).as(emptied.body()).isEqualTo(200);
        assertThat(emptied.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"4\"");
        JsonNode after = bob.tree(emptied);
        assertThat(after.path("version").asLong()).isEqualTo(4);
        assertThat(after.path("items").size()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deployment_targets WHERE project_id = ?",
                Integer.class, projectId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE project_id = ? AND action = 'TARGET_DELETE'",
                Integer.class, projectId)).isEqualTo(2);
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        createUser(admin, "carol", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Target root', '/tmp/apphub-target-root', SHA2('/tmp/apphub-target-root', 256), ?)
                """, adminId());
        long shared = insertProject("Target project", "target-project");
        insertProject("Hidden target project", "hidden-target-project");
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'VIEWER')",
                shared, userId("alice"));
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, 'MAINTAINER')",
                shared, userId("bob"));

        registerScript(admin, shared, "deploy-build", "COMMAND", "DEPLOY");
        registerScript(admin, shared, "deploy-start", "SERVICE", "DEPLOY");
        registerScript(admin, shared, "general-command", "COMMAND", "GENERAL");
        long disabled = registerScript(admin, shared, "disabled-build", "COMMAND", "DEPLOY").id();
        HttpResponse<String> disabling = admin.json("PUT",
                "/api/v1/projects/" + shared + "/scripts/" + disabled, Map.of("enabled", false), admin.csrf(), "\"1\"");
        assertThat(disabling.statusCode()).as(disabling.body()).isEqualTo(200);
        long archived = registerScript(admin, shared, "archived-build", "COMMAND", "DEPLOY").id();
        HttpResponse<String> archiving = admin.send("DELETE",
                "/api/v1/projects/" + shared + "/scripts/" + archived, null, "", admin.csrf(), null, "\"1\"");
        assertThat(archiving.statusCode()).as(archiving.body()).isEqualTo(204);
        registerScript(admin, hiddenProjectId(), "foreign-build", "COMMAND", "DEPLOY");
    }

    private ScriptRef registerScript(HttpBrowser admin, long projectId, String name, String kind, String category)
            throws Exception {
        HttpResponse<String> created = admin.json("POST", "/api/v1/projects/" + projectId + "/scripts",
                Map.of("name", name, "displayName", "Display " + name, "definition", Map.of(
                        "executable", "node", "argsTemplate", List.of("app.js"),
                        "parameterSchema", Map.of("type", "object", "properties", Map.of("profile",
                                        Map.of("type", "string", "maxLength", 64)),
                                "required", List.of("profile"), "additionalProperties", false),
                        "cwdRelativePath", ".", "kind", kind, "sensitiveCategory", category, "timeoutSeconds", 60)),
                admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode script = admin.tree(created);
        return new ScriptRef(Long.parseLong(script.path("id").asText()), script.path("currentVersionId").asText());
    }

    private Map<String, Object> item(String environment, String buildVersionId, String startVersionId) {
        return item(null, environment, "LOCAL_PROCESS", buildVersionId, startVersionId, "dist", 8080, "/health", 30);
    }

    private Map<String, Object> item(String id, String environment, String driver, String buildVersionId,
                                     String startVersionId, String artifactPath, int port, String healthPath,
                                     int healthTimeoutSeconds) {
        Map<String, Object> settings = new HashMap<>();
        if (id != null) {
            settings.put("id", id);
        }
        settings.put("environment", environment);
        settings.put("driver", driver);
        settings.put("buildScriptVersionId", buildVersionId);
        settings.put("startScriptVersionId", startVersionId);
        settings.put("artifactPath", artifactPath);
        settings.put("port", port);
        settings.put("healthPath", healthPath);
        settings.put("healthTimeoutSeconds", healthTimeoutSeconds);
        return settings;
    }

    private Map<String, Object> body(Object... items) {
        return Map.of("items", List.of(items));
    }

    private long targetId(JsonNode registry, String environment) {
        for (JsonNode item : registry.path("items")) {
            if (environment.equals(item.path("environment").asText())) {
                return Long.parseLong(item.path("id").asText());
            }
        }
        throw new AssertionError("No " + environment + " target in " + registry);
    }

    private String versionId(String scriptName) {
        return jdbc.queryForObject("""
                SELECT v.id FROM script_versions v JOIN project_scripts s ON s.id = v.script_id
                WHERE s.name = ? ORDER BY v.version_no DESC LIMIT 1
                """, Long.class, scriptName).toString();
    }

    private long insertHealthCheckJob(long projectId, long targetId, String key) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, ?, ?, 'HEALTH_CHECK', 'QUEUED', '{}', ?, ?, ?, SHA2('health', 256), ?, CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), targetId, adminId(), "project:" + projectId, key, "trace-" + key);
        return jdbc.queryForObject("SELECT id FROM execution_jobs WHERE idempotency_key = ?", Long.class, key);
    }

    private long sharedProjectId() {
        return projectId("Target project");
    }

    private long hiddenProjectId() {
        return projectId("Hidden target project");
    }

    private long projectId(String name) {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
    }

    private long insertProject(String name, String relativePath) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, ?, ?, SHA2(?, 256))
                """, rootId(), name, relativePath, relativePath);
        return projectId(name);
    }

    private long rootId() {
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Target root'", Long.class);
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

    private record ScriptRef(long id, String versionId) {
    }
}
