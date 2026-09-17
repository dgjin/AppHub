package dev.apphub.api.project;

import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
 * The append-only deployment history over real HTTP: rows come back newest first with the immutable release
 * embedded (digest rendered with the API prefix while the column stays raw lowercase hex), a running attempt
 * is never presented as a success, target filtering and paging stay windows of the same ordered log, and an
 * unauthorized project is concealed as missing even when its history exists.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DeploymentQueryHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path SNAPSHOTS = createDirectory("apphub-history-snapshots");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_deploy_query_test")
            .withUsername("apphub_deploy_query")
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
    void historyIsNewestFirstWithTheImmutableReleaseEmbedded() throws Exception {
        prepareFixture();
        HttpBrowser alice = login("alice", USER_PASSWORD);

        // Nothing has been appended yet, so the history is an honest empty window.
        JsonNode empty = alice.tree(alice.get(path(sharedProject())));
        assertThat(empty.path("total").asLong()).isZero();
        assertThat(empty.path("items").size()).isZero();

        insertHistory();

        JsonNode page = alice.tree(alice.get(path(sharedProject())));
        assertThat(page.path("total").asLong()).isEqualTo(2);
        JsonNode newest = page.path("items").get(0);
        JsonNode oldest = page.path("items").get(1);

        // The newest appended row first; an in-progress attempt is reported as in progress, not as a success.
        assertThat(newest.path("status").asText()).isEqualTo("BUILDING");
        assertThat(newest.path("operation").asText()).isEqualTo("DEPLOY");
        assertThat(newest.path("provenance").asText()).isEqualTo("native");
        assertThat(newest.path("requestedBy").asLong()).isEqualTo(userId("admin"));
        assertThat(newest.path("jobId").asLong()).isEqualTo(jobId("history-staging"));
        assertThat(newest.path("finishedAt").isNull()).isTrue();

        // The embedded release is the stored immutable record: the digest carries the API prefix while the
        // column stays raw lowercase hex, and the pinned versions travel with it.
        JsonNode stagingRelease = newest.path("release");
        assertThat(stagingRelease.path("version").asText()).isEqualTo("v2.0.0");
        assertThat(stagingRelease.path("verified").asBoolean()).isTrue();
        assertThat(stagingRelease.path("sourceRevision").asText()).matches("[a-f0-9]{64}");
        assertThat(stagingRelease.path("artifactDigest").asText())
                .isEqualTo("sha256:" + releaseDigest(targetId(sharedProject(), "STAGING")));
        assertThat(stagingRelease.path("buildScriptVersionId").asLong())
                .isEqualTo(version(sharedProject(), "deploy-build"));
        assertThat(stagingRelease.path("startScriptVersionId").asLong())
                .isEqualTo(version(sharedProject(), "deploy-start"));
        assertThat(stagingRelease.path("configVersionId").asLong())
                .isEqualTo(Long.parseLong(configId(sharedProject(), ".env")));

        assertThat(oldest.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(oldest.path("finishedAt").isNull()).isFalse();
        assertThat(oldest.path("release").path("version").asText()).isEqualTo("v1.0.0");

        // Target filtering stays a window of the same ordered log.
        JsonNode development = alice.tree(alice.get(path(sharedProject())
                + "?targetId=" + targetId(sharedProject(), "DEVELOPMENT")));
        assertThat(development.path("total").asLong()).isEqualTo(1);
        assertThat(development.path("items").get(0).path("release").path("version").asText()).isEqualTo("v1.0.0");
        JsonNode staging = alice.tree(alice.get(path(sharedProject())
                + "?targetId=" + targetId(sharedProject(), "STAGING")));
        assertThat(staging.path("total").asLong()).isEqualTo(1);
        assertThat(staging.path("items").get(0).path("release").path("version").asText()).isEqualTo("v2.0.0");
        // A target of another project matches nothing here, because the project scope is applied first.
        assertThat(alice.tree(alice.get(path(sharedProject())
                + "?targetId=" + targetId(hiddenProject(), "DEVELOPMENT"))).path("total").asLong()).isZero();

        // Paging splits the appended rows without overlap, and a page beyond the end stays empty.
        JsonNode first = alice.tree(alice.get(path(sharedProject()) + "?size=1&page=0"));
        JsonNode second = alice.tree(alice.get(path(sharedProject()) + "?size=1&page=1"));
        assertThat(first.path("total").asLong()).isEqualTo(2);
        assertThat(first.path("items").size()).isEqualTo(1);
        assertThat(second.path("items").size()).isEqualTo(1);
        assertThat(first.path("items").get(0).path("id").asText())
                .isNotEqualTo(second.path("items").get(0).path("id").asText());
        assertThat(alice.tree(alice.get(path(sharedProject()) + "?page=5")).path("items").size()).isZero();
    }

    @Test
    @Order(2)
    void foreignHistoryIsConcealedAndInvalidParametersAreRefused() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);

        // bob is not a member and alice was never added to the hidden project, although its history exists.
        bob.problem(bob.get(path(sharedProject())), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get(path(hiddenProject())), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get(path(999999)), 404, "PROJECT_NOT_FOUND");
        anonymous().problem(anonymous().get(path(sharedProject())), 401, "UNAUTHENTICATED");

        alice.problem(alice.get(path(sharedProject()) + "?page=-1"), 400, "INVALID_REQUEST");
        alice.problem(alice.get(path(sharedProject()) + "?size=0"), 400, "INVALID_REQUEST");
        alice.problem(alice.get(path(sharedProject()) + "?size=101"), 400, "INVALID_REQUEST");
        alice.problem(alice.get(path(sharedProject()) + "?targetId=0"), 400, "INVALID_REQUEST");
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('History root', '/tmp/apphub-history-root', SHA2('/tmp/apphub-history-root', 256), ?)
                """, userId("admin"));
        long shared = insertProject("History project", "history-project");
        long hidden = insertProject("Hidden history project", "hidden-history-project");
        insertMember(shared, "alice", "VIEWER", List.of());

        registerScript(admin, shared, "deploy-build", "COMMAND");
        registerScript(admin, shared, "deploy-start", "SERVICE");
        registerScript(admin, hidden, "deploy-build", "COMMAND");
        registerScript(admin, hidden, "deploy-start", "SERVICE");

        HttpResponse<String> sharedTargets = admin.json("PUT", "/api/v1/projects/" + shared + "/targets",
                Map.of("items", List.of(
                        item("DEVELOPMENT", versionId(shared, "deploy-build"), versionId(shared, "deploy-start")),
                        item("STAGING", versionId(shared, "deploy-build"), versionId(shared, "deploy-start")))),
                admin.csrf(), "\"0\"");
        assertThat(sharedTargets.statusCode()).as(sharedTargets.body()).isEqualTo(200);
        HttpResponse<String> hiddenTargets = admin.json("PUT", "/api/v1/projects/" + hidden + "/targets",
                Map.of("items", List.of(
                        item("DEVELOPMENT", versionId(hidden, "deploy-build"), versionId(hidden, "deploy-start")))),
                admin.csrf(), "\"0\"");
        assertThat(hiddenTargets.statusCode()).as(hiddenTargets.body()).isEqualTo(200);

        createConfig(admin, shared, ".env", Map.of("APP_PORT", set(8080)), Map.of());
        createConfig(admin, hidden, ".env", Map.of("APP_PORT", set(8080)), Map.of());
    }

    private void insertHistory() {
        long shared = sharedProject();
        long hidden = hiddenProject();
        long development = targetId(shared, "DEVELOPMENT");
        long staging = targetId(shared, "STAGING");
        long hiddenDevelopment = targetId(hidden, "DEVELOPMENT");
        long sharedConfig = Long.parseLong(configId(shared, ".env"));
        long hiddenConfig = Long.parseLong(configId(hidden, ".env"));

        long developmentRelease = insertRelease(shared, development, "v1.0.0", sharedConfig);
        long stagingRelease = insertRelease(shared, staging, "v2.0.0", sharedConfig);
        long hiddenRelease = insertRelease(hidden, hiddenDevelopment, "v9.9.9", hiddenConfig);

        long developmentJob = insertJob(shared, development, sharedConfig, "history-development");
        insertDeployment(shared, development, developmentJob, developmentRelease, sharedConfig, "SUCCEEDED");
        long stagingJob = insertJob(shared, staging, sharedConfig, "history-staging");
        insertDeployment(shared, staging, stagingJob, stagingRelease, sharedConfig, "BUILDING");
        long hiddenJob = insertJob(hidden, hiddenDevelopment, hiddenConfig, "history-hidden");
        insertDeployment(hidden, hiddenDevelopment, hiddenJob, hiddenRelease, hiddenConfig, "SUCCEEDED");
    }

    private long insertRelease(long projectId, long targetId, String label, long configVersionId) {
        jdbc.update("""
                INSERT INTO releases (project_id, target_id, version_label, source_revision, artifact_digest,
                    storage_key, build_script_version_id, start_script_version_id, config_version_id, verified,
                    created_at)
                VALUES (?, ?, ?, SHA2('revision', 256), SHA2('artifact', 256), 'fixture/key.bin', ?, ?, ?, b'1',
                    CURRENT_TIMESTAMP(6))
                """, projectId, targetId, label, version(projectId, "deploy-build"),
                version(projectId, "deploy-start"), configVersionId);
        return jdbc.queryForObject("SELECT id FROM releases WHERE target_id = ? AND version_label = ?",
                Long.class, targetId, label);
    }

    private long insertJob(long projectId, long targetId, long configVersionId, String traceId) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, type, status, payload, requested_by,
                    build_script_version_id, start_script_version_id, config_version_id,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, ?, ?, 'DEPLOY', 'SUCCEEDED', '{}', ?, ?, ?, ?, ?, ?, SHA2(?, 256), ?, CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), targetId, userId("admin"), version(projectId, "deploy-build"),
                version(projectId, "deploy-start"), configVersionId, "project:" + projectId,
                "history-job-" + traceId, "DEPLOY", traceId);
        return jdbc.queryForObject("SELECT id FROM execution_jobs WHERE trace_id = ?", Long.class, traceId);
    }

    private void insertDeployment(long projectId, long targetId, long jobId, long releaseId, long configVersionId,
                                  String status) {
        jdbc.update("""
                INSERT INTO deployments (project_id, target_id, job_id, release_id, config_version_id, operation,
                    status, requested_by, started_at, created_at)
                VALUES (?, ?, ?, ?, ?, 'DEPLOY', ?, ?, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, projectId, targetId, jobId, releaseId, configVersionId, status, userId("admin"));
        if ("SUCCEEDED".equals(status)) {
            jdbc.update("UPDATE deployments SET finished_at = DATE_ADD(created_at, INTERVAL 1 SECOND) WHERE job_id = ?",
                    jobId);
        }
    }

    private String releaseDigest(long targetId) {
        return jdbc.queryForObject("SELECT artifact_digest FROM releases WHERE target_id = ? AND version_label = ?",
                String.class, targetId, "v2.0.0");
    }

    private long insertProject(String name, String relativePath) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, ?, ?, SHA2(?, 256))
                """, rootId(), name, relativePath, relativePath);
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = ?", Long.class, name);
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

    private void createConfig(HttpBrowser admin, long projectId, String relativePath, Map<String, Object> fields,
                              Map<String, Object> secrets) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("relativePath", relativePath);
        body.put("baseVersion", 0);
        body.put("fields", fields);
        body.put("secrets", secrets);
        HttpResponse<String> created = admin.json("POST", "/api/v1/projects/" + projectId + "/config-versions",
                body, admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    }

    private void registerScript(HttpBrowser admin, long projectId, String name, String kind) throws Exception {
        HttpResponse<String> created = admin.json("POST", "/api/v1/projects/" + projectId + "/scripts",
                Map.of("name", name, "displayName", "Display " + name, "definition", Map.of(
                        "executable", "node", "argsTemplate", List.of("build.js", "{profile}"),
                        "parameterSchema", Map.of("type", "object", "properties", Map.of("profile",
                                        Map.of("type", "string", "maxLength", 64)),
                                "required", List.of("profile"), "additionalProperties", false),
                        "cwdRelativePath", ".", "kind", kind, "sensitiveCategory", "DEPLOY", "timeoutSeconds", 60)),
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

    private Map<String, Object> set(Object value) {
        return Map.of("op", "set", "value", value);
    }

    private String path(long projectId) {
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

    private long version(long projectId, String scriptName) {
        return jdbc.queryForObject("""
                SELECT v.id FROM script_versions v JOIN project_scripts s ON s.id = v.script_id
                WHERE v.project_id = ? AND s.name = ? ORDER BY v.version_no DESC LIMIT 1
                """, Long.class, projectId, scriptName);
    }

    private String versionId(long projectId, String scriptName) {
        return version(projectId, scriptName) + "";
    }

    private long jobId(String traceId) {
        return jdbc.queryForObject("SELECT id FROM execution_jobs WHERE trace_id = ?", Long.class, traceId);
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'History project'", Long.class);
    }

    private long hiddenProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Hidden history project'", Long.class);
    }

    private long rootId() {
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'History root'", Long.class);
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
