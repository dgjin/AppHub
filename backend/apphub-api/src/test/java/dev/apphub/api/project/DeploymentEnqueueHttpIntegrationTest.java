package dev.apphub.api.project;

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
 * The deployment submission over real HTTP and MySQL: a version-pinned enqueue for maintainers with the
 * environment capability, guarded by the selected target's tag, a closed request body that carries no
 * command or artifact path, strict refusals for withdrawn scripts and occupied labels, and an idempotent
 * 202 that is a queued task and never a deployment or health verdict.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DeploymentEnqueueHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path SNAPSHOTS = createDirectory("apphub-deploy-snapshots");
    private static final Path SECRETS = createDirectory("apphub-deploy-secrets");
    private static final String MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_deploy_test")
            .withUsername("apphub_deploy")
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
    void onlyAMaintainerWithTheCapabilityQueuesAndTheTargetTagGuardsTheSubmission() throws Exception {
        prepareFixture();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpBrowser carol = login("carol", USER_PASSWORD);
        long projectId = sharedProjectId();
        String path = deployPath(projectId);
        long development = targetId(projectId, "DEVELOPMENT");
        String config = configId(projectId, ".env");
        Map<String, Object> request = request(development, "v1.0.0", config);

        // Only a maintainer may queue; a viewer is forbidden and an outsider cannot see the project at all.
        alice.problem(send(alice, path, request, "alice-key-1", "\"0\""), 403, "FORBIDDEN");
        carol.problem(send(carol, path, request, "carol-key-1", "\"0\""), 404, "PROJECT_NOT_FOUND");

        // A missing, malformed or stale target tag never reaches the queue.
        bob.problem(send(bob, path, request, "bob-key-missing", null), 400, "INVALID_REQUEST");
        bob.problem(send(bob, path, request, "bob-key-malformed", "not-a-tag"), 400, "INVALID_REQUEST");
        bob.problem(send(bob, path, request, "bob-key-stale", "\"9\""), 412, "PRECONDITION_FAILED");

        // The body is a closed contract: no artifact path, command text or unknown property travels with it.
        Map<String, Object> withArtifact = new LinkedHashMap<>(request);
        withArtifact.put("artifactPath", "dist");
        bob.problem(send(bob, path, withArtifact, "bob-key-artifact", "\"0\""), 400, "INVALID_REQUEST");
        Map<String, Object> withCommand = new LinkedHashMap<>(request);
        withCommand.put("buildCommand", "npm run build");
        bob.problem(send(bob, path, withCommand, "bob-key-command", "\"0\""), 400, "INVALID_REQUEST");
        bob.problem(send(bob, path, request(development, "bad version!", config), "bob-key-label", "\"0\""),
                400, "INVALID_REQUEST");
        bob.problem(send(bob, path, request(development, "v1.0.0", "abc"), "bob-key-config", "\"0\""),
                400, "INVALID_REQUEST");
        bob.problem(send(bob, path, request(0, "v1.0.0", config), "bob-key-zero", "\"0\""),
                400, "INVALID_REQUEST");

        // An unknown target stays concealed, and the reserved container driver is refused here as well.
        bob.problem(send(bob, path, request(999999, "v1.0.0", config), "bob-key-unknown", "\"0\""),
                404, "TARGET_NOT_FOUND");
        bob.problem(send(bob, path, request(targetId(projectId, "STAGING"), "v1.0.0", config),
                "bob-key-container", "\"0\""), 400, "UNSUPPORTED_DRIVER");

        // Nothing above queued a job.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'DEPLOY'",
                Integer.class)).isZero();
    }

    @Test
    @Order(2)
    void withdrawnScriptsForeignConfigurationsAndTakenLabelsAreRefusedWithoutQueuing() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpBrowser dave = login("dave", USER_PASSWORD);
        long projectId = sharedProjectId();
        String path = deployPath(projectId);
        long development = targetId(projectId, "DEVELOPMENT");
        String config = configId(projectId, ".env");
        String secretConfig = configId(projectId, "deploy.env");

        // A build script withdrawn after the target was pinned is refused at submission time.
        long buildScript = scriptId(projectId, "deploy-build");
        setScriptEnabled(admin, projectId, buildScript, false);
        bob.problem(send(bob, path, request(development, "v1.0.0", config), "bob-key-disabled", "\"0\""),
                409, "SCRIPT_UNAVAILABLE");
        setScriptEnabled(admin, projectId, buildScript, true);

        // A target pinning the wrong kind or a non-deploy version cannot be deployed.
        long staging = targetId(projectId, "STAGING");
        jdbc.update("UPDATE deployment_targets SET driver = 'LOCAL_PROCESS', build_script_version_id = ? WHERE id = ?",
                version(projectId, "deploy-start"), staging);
        bob.problem(send(bob, path, request(staging, "v1.0.0", config), "bob-key-kind", "\"0\""),
                409, "SCRIPT_KIND_MISMATCH");
        jdbc.update("UPDATE deployment_targets SET build_script_version_id = ? WHERE id = ?",
                version(projectId, "general-command"), staging);
        bob.problem(send(bob, path, request(staging, "v1.0.0", config), "bob-key-category", "\"0\""),
                409, "SCRIPT_CATEGORY_FORBIDDEN");

        // The pinned configuration must be a real version of this very project.
        bob.problem(send(bob, path, request(development, "v1.0.0", "999999"), "bob-key-noconfig", "\"0\""),
                404, "CONFIG_VERSION_NOT_FOUND");
        bob.problem(send(bob, path, request(development, "v1.0.0", configId(hiddenProjectId(), ".env")),
                "bob-key-foreign", "\"0\""), 404, "CONFIG_VERSION_NOT_FOUND");

        // Referencing secrets demands SECRET_USE, which dave was not granted.
        dave.problem(send(dave, path, request(development, "v1.0.0", secretConfig), "dave-key-secret", "\"0\""),
                403, "FORBIDDEN");

        // A label already registered for the target cannot be queued again.
        insertRelease(projectId, development, "taken-1", config);
        bob.problem(send(bob, path, request(development, "taken-1", config), "bob-key-taken", "\"0\""),
                409, "RELEASE_EXISTS");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'DEPLOY'",
                Integer.class)).isZero();
    }

    @Test
    @Order(3)
    void anAcceptedSubmissionFreezesEverythingTheRunnerNeedsAndReplaysIdempotently() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProjectId();
        String path = deployPath(projectId);
        long development = targetId(projectId, "DEVELOPMENT");
        String secretConfig = configId(projectId, "deploy.env");
        Map<String, Object> request = request(development, "v1.0.0", secretConfig);

        HttpResponse<String> accepted = send(bob, path, request, "deploy-ok-1", "\"0\"");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        JsonNode task = bob.tree(accepted);
        assertThat(task.path("jobId").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(task.path("status").asText()).isEqualTo("QUEUED");
        // A 202 is a queued task, never a deployment or health verdict.
        assertThat(accepted.body()).doesNotContain("SUCCEEDED", "activeRelease");

        long jobId = Long.parseLong(task.path("jobId").asText());
        Map<String, Object> job = jdbc.queryForMap("""
                SELECT project_id, target_id, build_script_version_id, start_script_version_id, config_version_id,
                    type, status, idempotency_scope, idempotency_key, requested_by, lease_owner, payload
                FROM execution_jobs WHERE id = ?
                """, jobId);
        assertThat(job).containsEntry("project_id", projectId).containsEntry("target_id", development)
                .containsEntry("build_script_version_id", version(projectId, "deploy-build"))
                .containsEntry("start_script_version_id", version(projectId, "deploy-start"))
                .containsEntry("config_version_id", Long.parseLong(secretConfig))
                .containsEntry("type", "DEPLOY").containsEntry("status", "QUEUED")
                .containsEntry("idempotency_scope", "project:" + projectId)
                .containsEntry("idempotency_key", "deploy-ok-1")
                .containsEntry("requested_by", userId("bob")).containsEntry("lease_owner", null);

        // The payload is the frozen contract: the pinned artifact path and approved invocation, with the
        // unsupplied placeholder omitted, and nothing the caller could have typed itself.
        JsonNode payload = json.readTree((String) job.get("payload"));
        assertThat(payload.path("version").asText()).isEqualTo("v1.0.0");
        assertThat(payload.path("artifactPath").asText()).isEqualTo("dist");
        assertThat(payload.path("executable").asText()).isEqualTo("node");
        assertThat(payload.path("cwdRelativePath").asText()).isEqualTo(".");
        assertThat(payload.path("timeoutSeconds").asInt()).isEqualTo(60);
        assertThat(payload.path("argv")).extracting(JsonNode::asText).containsExactly("build.js");

        // The deployment record is appended in the same transaction, still QUEUED with no release attached.
        Map<String, Object> deployment = jdbc.queryForMap("""
                SELECT project_id, target_id, job_id, config_version_id, operation, status, release_id, requested_by
                FROM deployments WHERE job_id = ?
                """, jobId);
        assertThat(deployment).containsEntry("project_id", projectId).containsEntry("target_id", development)
                .containsEntry("config_version_id", Long.parseLong(secretConfig))
                .containsEntry("operation", "DEPLOY").containsEntry("status", "QUEUED")
                .containsEntry("release_id", null).containsEntry("requested_by", userId("bob"));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_events WHERE project_id = ? AND action = 'DEPLOY_QUEUE'
                """, Integer.class, projectId)).isEqualTo(1);

        // A replay with the same key and body returns the same task without a second job.
        HttpResponse<String> replay = send(bob, path, request, "deploy-ok-1", "\"0\"");
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
        assertThat(bob.tree(replay).path("jobId").asText()).isEqualTo(Long.toString(jobId));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'DEPLOY'",
                Integer.class)).isEqualTo(1);

        // The same key for a different request is a conflict, never a silent second deployment.
        bob.problem(send(bob, path, request(development, "v2.0.0", secretConfig), "deploy-ok-1", "\"0\""),
                409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'DEPLOY'",
                Integer.class)).isEqualTo(1);
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        createUser(admin, "carol", "USER");
        createUser(admin, "dave", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Deploy root', '/tmp/apphub-deploy-root', SHA2('/tmp/apphub-deploy-root', 256), ?)
                """, adminId());
        long shared = insertProject("Deploy project", "deploy-project");
        long hidden = insertProject("Hidden deploy project", "hidden-deploy-project");
        insertMember(shared, "alice", "VIEWER", List.of());
        insertMember(shared, "bob", "MAINTAINER", List.of("DEPLOY_NONPROD", "SECRET_USE"));
        insertMember(shared, "dave", "MAINTAINER", List.of("DEPLOY_NONPROD"));

        registerScript(admin, shared, "deploy-build", "COMMAND", "DEPLOY");
        registerScript(admin, shared, "deploy-start", "SERVICE", "DEPLOY");
        registerScript(admin, shared, "general-command", "COMMAND", "GENERAL");

        // The accepted registry pins the approved build/start versions for the shared project.
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpResponse<String> saved = bob.json("PUT", "/api/v1/projects/" + shared + "/targets",
                Map.of("items", List.of(item("DEVELOPMENT", versionId("deploy-build"), versionId("deploy-start")))),
                bob.csrf(), "\"0\"");
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);

        // A reserved-driver target can only exist in the database, because the registry refuses to store it.
        insertTarget(shared, "STAGING", "CONTAINER", version(shared, "deploy-build"), version(shared, "deploy-start"));

        // An ordinary configuration, a secret-referencing one, and one in a project the caller cannot see.
        createConfig(admin, shared, ".env", Map.of("APP_PORT", set(8080)), Map.of());
        String secretVersionId = createSecretVersion(admin, shared);
        createConfig(admin, shared, "deploy.env", Map.of(), Map.of("TOKEN", secretSet(secretVersionId)));
        createConfig(admin, hidden, ".env", Map.of("APP_PORT", set(8080)), Map.of());
    }

    private ScriptRef registerScript(HttpBrowser admin, long projectId, String name, String kind, String category)
            throws Exception {
        HttpResponse<String> created = admin.json("POST", "/api/v1/projects/" + projectId + "/scripts",
                Map.of("name", name, "displayName", "Display " + name, "definition", Map.of(
                        "executable", "node", "argsTemplate", List.of("build.js", "{profile}"),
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
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("environment", environment);
        settings.put("driver", "LOCAL_PROCESS");
        settings.put("buildScriptVersionId", buildVersionId);
        settings.put("startScriptVersionId", startVersionId);
        settings.put("artifactPath", "dist");
        settings.put("port", 8080);
        settings.put("healthPath", "/health");
        settings.put("healthTimeoutSeconds", 30);
        return settings;
    }

    private Map<String, Object> request(long targetId, String version, String configVersionId) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("targetId", Long.toString(targetId));
        request.put("version", version);
        request.put("configVersionId", configVersionId);
        return request;
    }

    private HttpResponse<String> send(HttpBrowser browser, String path, Map<String, Object> request,
                                      String idempotencyKey, String ifMatch) throws Exception {
        return browser.send("POST", path, "application/json", json.writeValueAsString(request), browser.csrf(),
                idempotencyKey, ifMatch);
    }

    private String createConfig(HttpBrowser admin, long projectId, String relativePath, Map<String, Object> fields,
                                Map<String, Object> secrets) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("relativePath", relativePath);
        body.put("baseVersion", 0);
        body.put("fields", fields);
        body.put("secrets", secrets);
        HttpResponse<String> created = admin.json("POST", "/api/v1/projects/" + projectId + "/config-versions",
                body, admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return admin.tree(created).path("id").asText();
    }

    private String createSecretVersion(HttpBrowser admin, long projectId) throws Exception {
        HttpResponse<String> stored = admin.json("PUT", "/api/v1/projects/" + projectId + "/secrets/TOKEN",
                Map.of("baseVersion", 0, "op", "set", "value", "token-value-2b7"), admin.csrf());
        assertThat(stored.statusCode()).as(stored.body()).isEqualTo(200);
        return jdbc.queryForObject("SELECT current_version_id FROM project_secrets WHERE project_id = ?",
                Long.class, projectId).toString();
    }

    private void setScriptEnabled(HttpBrowser admin, long projectId, long scriptId, boolean enabled)
            throws Exception {
        long version = jdbc.queryForObject("SELECT version FROM project_scripts WHERE id = ?", Long.class, scriptId);
        HttpResponse<String> response = admin.json("PUT", "/api/v1/projects/" + projectId + "/scripts/" + scriptId,
                Map.of("enabled", enabled), admin.csrf(), "\"" + version + "\"");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    private void insertTarget(long projectId, String environment, String driver, long buildVersionId,
                              long startVersionId) {
        jdbc.update("""
                INSERT INTO deployment_targets (project_id, environment, driver, build_script_version_id,
                    start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, version)
                VALUES (?, ?, ?, ?, ?, 'dist', 8080, '/health', 30, 0)
                """, projectId, environment, driver, buildVersionId, startVersionId);
    }

    private void insertRelease(long projectId, long targetId, String label, String configVersionId) {
        jdbc.update("""
                INSERT INTO releases (project_id, target_id, version_label, source_revision, artifact_digest,
                    storage_key, build_script_version_id, start_script_version_id, config_version_id, verified,
                    created_at)
                VALUES (?, ?, ?, SHA2('revision', 256), SHA2('artifact', 256), 'fixture/key.bin', ?, ?, ?, b'1',
                    CURRENT_TIMESTAMP(6))
                """, projectId, targetId, label, version(projectId, "deploy-build"),
                version(projectId, "deploy-start"), Long.parseLong(configVersionId));
    }

    private void insertMember(long projectId, String username, String role, List<String> capabilities) {
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, ?)",
                projectId, userId(username), role);
        long memberId = jdbc.queryForObject("SELECT id FROM project_members WHERE project_id = ? AND user_id = ?",
                Long.class, projectId, userId(username));
        for (String capability : capabilities) {
            jdbc.update("INSERT INTO project_member_capabilities (member_id, capability) VALUES (?, ?)",
                    memberId, capability);
        }
    }

    private String deployPath(long projectId) {
        return "/api/v1/projects/" + projectId + "/deployments";
    }

    private long targetId(long projectId, String environment) {
        return jdbc.queryForObject("SELECT id FROM deployment_targets WHERE project_id = ? AND environment = ?",
                Long.class, projectId, environment);
    }

    private String configId(long projectId, String relativePath) {
        return jdbc.queryForObject("""
                SELECT v.id FROM config_versions v JOIN project_configs c ON c.id = v.config_id
                WHERE v.project_id = ? AND c.relative_path = ? ORDER BY v.version_no DESC LIMIT 1
                """, Long.class, projectId, relativePath).toString();
    }

    private long scriptId(long projectId, String name) {
        return jdbc.queryForObject("SELECT id FROM project_scripts WHERE project_id = ? AND name = ?", Long.class,
                projectId, name);
    }

    private long version(long projectId, String scriptName) {
        return jdbc.queryForObject("""
                SELECT v.id FROM script_versions v JOIN project_scripts s ON s.id = v.script_id
                WHERE v.project_id = ? AND s.name = ? ORDER BY v.version_no DESC LIMIT 1
                """, Long.class, projectId, scriptName);
    }

    private String versionId(String scriptName) {
        return version(sharedProjectId(), scriptName) + "";
    }

    private long sharedProjectId() {
        return projectId("Deploy project");
    }

    private long hiddenProjectId() {
        return projectId("Hidden deploy project");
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
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Deploy root'", Long.class);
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

    private Map<String, Object> set(Object value) {
        return Map.of("op", "set", "value", value);
    }

    private Map<String, Object> secretSet(String secretVersionId) {
        return Map.of("op", "set", "secretVersionId", secretVersionId);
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
