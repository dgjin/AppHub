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
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The target-level deployment and rollback authorization over real HTTP and MySQL, re-evaluated on every
 * submission: the environment of the stored target decides whether DEPLOY_NONPROD or DEPLOY_PROD is
 * required, and a withdrawn capability, a downgraded role or a disabled account refuses the request -
 * including the idempotent replay of an already accepted key. A refusal queues nothing and stages no audit
 * event; once the authorization is restored the same key replays to the same queued job.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DeployAuthorizationRevocationHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path SNAPSHOTS = createDirectory("apphub-deploy-auth-snapshots");
    private static final Path SECRETS = createDirectory("apphub-deploy-auth-secrets");
    private static final String MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_deploy_auth_test")
            .withUsername("apphub_deploy_auth")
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
    void aWithdrawnAuthorizationRefusesTheSubmissionAndItsReplayUntilItIsRestored() throws Exception {
        prepareFixture();
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = deployProjectId();
        String path = deployPath(projectId);
        long development = targetId(projectId, "DEVELOPMENT");
        Map<String, Object> request = deployRequest(development, "v1.0.0", configId(projectId, ".env"));

        // The accepted submission freezes the requester into the job and stages exactly one audit event.
        HttpResponse<String> accepted = send(bob, path, request, "auth-revoked-1", "\"0\"");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        long jobId = Long.parseLong(bob.tree(accepted).path("jobId").asText());
        assertThat(bob.tree(accepted).path("status").asText()).isEqualTo("QUEUED");
        assertThat(jdbc.queryForMap("""
                SELECT project_id, target_id, type, status, requested_by, idempotency_key FROM execution_jobs
                WHERE id = ?
                """, jobId)).containsEntry("project_id", projectId).containsEntry("target_id", development)
                .containsEntry("type", "DEPLOY").containsEntry("status", "QUEUED")
                .containsEntry("requested_by", userId("bob")).containsEntry("idempotency_key", "auth-revoked-1");
        assertThat(jobCount(projectId, "DEPLOY")).isEqualTo(1);
        assertThat(auditCount(projectId, "DEPLOY_QUEUE")).isEqualTo(1);

        // The capability is withdrawn: a new submission and even the replay of the accepted key are refused,
        // so a revocation cannot be bypassed by repeating a request that was already approved once.
        setCapabilities(projectId, "bob", List.of());
        bob.problem(send(bob, path, request, "auth-revoked-2", "\"0\""), 403, "FORBIDDEN");
        bob.problem(send(bob, path, request, "auth-revoked-1", "\"0\""), 403, "FORBIDDEN");
        assertThat(jobCount(projectId, "DEPLOY")).isEqualTo(1);
        assertThat(auditCount(projectId, "DEPLOY_QUEUE")).isEqualTo(1);

        // Downgrading the membership to operator refuses it just the same, capabilities or not.
        setCapabilities(projectId, "bob", List.of("DEPLOY_NONPROD"));
        setRole(projectId, "bob", "OPERATOR");
        bob.problem(send(bob, path, request, "auth-role-1", "\"0\""), 403, "FORBIDDEN");
        setRole(projectId, "bob", "MAINTAINER");
        assertThat(jobCount(projectId, "DEPLOY")).isEqualTo(1);
        assertThat(auditCount(projectId, "DEPLOY_QUEUE")).isEqualTo(1);

        // A disabled account cannot authenticate at all, whatever capability it still holds: the session is
        // rejected before CSRF or authorization, so the token is taken while the account is still usable.
        HttpBrowser.Token csrfToken = bob.csrf();
        jdbc.update("UPDATE app_users SET enabled = b'0' WHERE id = ?", userId("bob"));
        HttpResponse<String> disabled = bob.send("POST", path, "application/json",
                json.writeValueAsString(request), csrfToken, "auth-disabled-1", "\"0\"");
        bob.problem(disabled, 401, "UNAUTHENTICATED");
        assertThat(jobCount(projectId, "DEPLOY")).isEqualTo(1);
        assertThat(auditCount(projectId, "DEPLOY_QUEUE")).isEqualTo(1);

        // Restored, the very same key replays to the very same queued job: no second job, no second audit.
        jdbc.update("UPDATE app_users SET enabled = b'1' WHERE id = ?", userId("bob"));
        HttpBrowser restored = login("bob", USER_PASSWORD);
        HttpResponse<String> replay = send(restored, path, request, "auth-revoked-1", "\"0\"");
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
        assertThat(restored.tree(replay).path("jobId").asText()).isEqualTo(Long.toString(jobId));
        assertThat(jobCount(projectId, "DEPLOY")).isEqualTo(1);
        assertThat(auditCount(projectId, "DEPLOY_QUEUE")).isEqualTo(1);
    }

    @Test
    @Order(2)
    void theStoredTargetEnvironmentSelectsWhichCapabilityTheSubmissionNeeds() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = deployProjectId();
        String path = deployPath(projectId);
        long development = targetId(projectId, "DEVELOPMENT");
        long production = targetId(projectId, "PRODUCTION");
        String config = configId(projectId, ".env");

        // Deploying to the production target needs DEPLOY_PROD, which a nonproduction capability cannot buy.
        assertThat(jdbc.queryForObject("SELECT environment FROM deployment_targets WHERE id = ?", String.class,
                production)).isEqualTo("PRODUCTION");
        bob.problem(send(bob, path, deployRequest(production, "v1.0.0", config), "auth-prod-1", "\"0\""),
                403, "FORBIDDEN");

        // With only DEPLOY_PROD the nonproduction target is refused and the production one is accepted.
        setCapabilities(projectId, "bob", List.of("DEPLOY_PROD"));
        bob.problem(send(bob, path, deployRequest(development, "v9.9.9", config), "auth-dev-prod-1", "\"0\""),
                403, "FORBIDDEN");
        HttpResponse<String> accepted = send(bob, path, deployRequest(production, "v1.0.0", config),
                "auth-prod-2", "\"0\"");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        long jobId = Long.parseLong(bob.tree(accepted).path("jobId").asText());
        Map<String, Object> job = jdbc.queryForMap("SELECT target_id, requested_by FROM execution_jobs WHERE id = ?",
                jobId);
        assertThat(job).containsEntry("target_id", production).containsEntry("requested_by", userId("bob"));

        // The refusals queued nothing and staged no audit event; the acceptance is the second one.
        assertThat(jobCount(projectId, "DEPLOY")).isEqualTo(2);
        assertThat(auditCount(projectId, "DEPLOY_QUEUE")).isEqualTo(2);
    }

    @Test
    @Order(3)
    void theRollbackSubmissionAppliesTheSameTargetLevelCapabilities() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = rollbackProjectId();
        long development = targetId(projectId, "DEVELOPMENT");
        long production = targetId(projectId, "PRODUCTION");
        String config = configId(projectId, ".env");
        insertRelease(projectId, development, "v2.0.0", config);
        insertRelease(projectId, production, "v1.0.0", config);
        long developmentRelease = releaseId(development, "v2.0.0");
        long productionRelease = releaseId(production, "v1.0.0");
        String developmentPath = rollbackPath(development);
        String productionPath = rollbackPath(production);

        // A withdrawn capability refuses the rollback exactly like the deploy: nothing is queued.
        setCapabilities(projectId, "bob", List.of());
        bob.problem(send(bob, developmentPath, rollbackRequest(developmentRelease), "auth-rb-revoked-1", "\"0\""),
                403, "FORBIDDEN");
        assertThat(jobCount(projectId, "ROLLBACK")).isZero();

        // With only DEPLOY_NONPROD the production restore is refused and the nonproduction one is accepted;
        // the accepted key replays idempotently to the same queued job even while the target is busy.
        setCapabilities(projectId, "bob", List.of("DEPLOY_NONPROD"));
        bob.problem(send(bob, productionPath, rollbackRequest(productionRelease), "auth-rb-prod-1", "\"0\""),
                403, "FORBIDDEN");
        HttpResponse<String> developmentAccepted = send(bob, developmentPath,
                rollbackRequest(developmentRelease), "auth-rb-dev-1", "\"0\"");
        assertThat(developmentAccepted.statusCode()).as(developmentAccepted.body()).isEqualTo(202);
        long developmentJob = Long.parseLong(bob.tree(developmentAccepted).path("jobId").asText());
        HttpResponse<String> developmentReplay = send(bob, developmentPath, rollbackRequest(developmentRelease),
                "auth-rb-dev-1", "\"0\"");
        assertThat(developmentReplay.statusCode()).as(developmentReplay.body()).isEqualTo(202);
        assertThat(bob.tree(developmentReplay).path("jobId").asText()).isEqualTo(Long.toString(developmentJob));

        // The production capability is what was missing: with it the same production release is accepted.
        setCapabilities(projectId, "bob", List.of("DEPLOY_NONPROD", "DEPLOY_PROD"));
        HttpResponse<String> productionAccepted = send(bob, productionPath, rollbackRequest(productionRelease),
                "auth-rb-prod-2", "\"0\"");
        assertThat(productionAccepted.statusCode()).as(productionAccepted.body()).isEqualTo(202);
        long productionJob = Long.parseLong(bob.tree(productionAccepted).path("jobId").asText());

        assertThat(jdbc.queryForMap("SELECT target_id, status, requested_by FROM execution_jobs WHERE id = ?",
                developmentJob)).containsEntry("target_id", development).containsEntry("status", "QUEUED")
                .containsEntry("requested_by", userId("bob"));
        assertThat(jdbc.queryForMap("SELECT target_id, status, requested_by FROM execution_jobs WHERE id = ?",
                productionJob)).containsEntry("target_id", production).containsEntry("status", "QUEUED")
                .containsEntry("requested_by", userId("bob"));
        assertThat(jobCount(projectId, "ROLLBACK")).isEqualTo(2);
        assertThat(auditCount(projectId, "ROLLBACK_QUEUE")).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM deployments WHERE project_id = ? AND operation = 'ROLLBACK'
                """, Integer.class, projectId)).isEqualTo(2);
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Deploy auth root', '/tmp/apphub-deploy-auth-root', SHA2('/tmp/apphub-deploy-auth-root', 256), ?)
                """, adminId());
        long deployProject = insertProject("Deploy authorization project", "deploy-authorization-project");
        long rollbackProject = insertProject("Rollback authorization project", "rollback-authorization-project");
        insertMember(deployProject, "bob", "MAINTAINER", List.of("DEPLOY_NONPROD"));
        insertMember(rollbackProject, "bob", "MAINTAINER", List.of("DEPLOY_NONPROD"));

        registerScript(admin, deployProject, "deploy-build", "COMMAND", "DEPLOY");
        registerScript(admin, deployProject, "deploy-start", "SERVICE", "DEPLOY");
        registerScript(admin, rollbackProject, "deploy-build", "COMMAND", "DEPLOY");
        registerScript(admin, rollbackProject, "deploy-start", "SERVICE", "DEPLOY");

        // Both projects register a nonproduction and a production target through the accepted registry.
        HttpBrowser bob = login("bob", USER_PASSWORD);
        for (long projectId : List.of(deployProject, rollbackProject)) {
            HttpResponse<String> saved = bob.json("PUT", "/api/v1/projects/" + projectId + "/targets",
                    Map.of("items", List.of(
                            item("DEVELOPMENT", versionId(projectId, "deploy-build"),
                                    versionId(projectId, "deploy-start")),
                            item("PRODUCTION", versionId(projectId, "deploy-build"),
                                    versionId(projectId, "deploy-start")))),
                    bob.csrf(), "\"0\"");
            assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        }

        createConfig(admin, deployProject, ".env", Map.of("APP_PORT", set(8080)), Map.of());
        createConfig(admin, rollbackProject, ".env", Map.of("APP_PORT", set(8080)), Map.of());
    }

    private void registerScript(HttpBrowser admin, long projectId, String name, String kind, String category)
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

    private Map<String, Object> deployRequest(long targetId, String version, String configVersionId) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("targetId", Long.toString(targetId));
        request.put("version", version);
        request.put("configVersionId", configVersionId);
        return request;
    }

    private Map<String, Object> rollbackRequest(long releaseId) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("releaseId", Long.toString(releaseId));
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

    /** The capabilities of a member are replaced as a whole, exactly as an approval edit would. */
    private void setCapabilities(long projectId, String username, List<String> capabilities) {
        long memberId = jdbc.queryForObject("SELECT id FROM project_members WHERE project_id = ? AND user_id = ?",
                Long.class, projectId, userId(username));
        jdbc.update("DELETE FROM project_member_capabilities WHERE member_id = ?", memberId);
        for (String capability : capabilities) {
            jdbc.update("INSERT INTO project_member_capabilities (member_id, capability) VALUES (?, ?)",
                    memberId, capability);
        }
    }

    private void setRole(long projectId, String username, String role) {
        jdbc.update("UPDATE project_members SET project_role = ? WHERE project_id = ? AND user_id = ?",
                role, projectId, userId(username));
    }

    private String deployPath(long projectId) {
        return "/api/v1/projects/" + projectId + "/deployments";
    }

    private String rollbackPath(long targetId) {
        return "/api/v1/targets/" + targetId + "/rollbacks";
    }

    private int jobCount(long projectId, String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE project_id = ? AND type = ?",
                Integer.class, projectId, type);
    }

    private int auditCount(long projectId, String action) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE project_id = ? AND action = ?",
                Integer.class, projectId, action);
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

    private long releaseId(long targetId, String label) {
        return jdbc.queryForObject("SELECT id FROM releases WHERE target_id = ? AND version_label = ?", Long.class,
                targetId, label);
    }

    private long version(long projectId, String scriptName) {
        return jdbc.queryForObject("""
                SELECT v.id FROM script_versions v JOIN project_scripts s ON s.id = v.script_id
                WHERE v.project_id = ? AND s.name = ? ORDER BY v.version_no DESC LIMIT 1
                """, Long.class, projectId, scriptName);
    }

    private String versionId(long projectId, String scriptName) {
        return version(projectId, scriptName) + "";
    }

    private long deployProjectId() {
        return projectId("Deploy authorization project");
    }

    private long rollbackProjectId() {
        return projectId("Rollback authorization project");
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
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Deploy auth root'", Long.class);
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
