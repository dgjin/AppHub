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
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
 * Deployment concurrency over real HTTP and MySQL: an in-flight deployment blocks new submissions of the
 * same target with 409 TARGET_BUSY while idempotent replays and other targets keep working, the execution
 * lease alone blocks a target even without an active deployment row, and two concurrent submissions of one
 * target produce exactly one accepted queued task.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DeploymentConcurrencyHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path SNAPSHOTS = createDirectory("apphub-concurrency-snapshots");
    private static final Path SECRETS = createDirectory("apphub-concurrency-secrets");
    private static final String MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_concurrency_test")
            .withUsername("apphub_concurrency")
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
    void anInFlightDeployBlocksNewSubmissionsWhileReplaysAndOtherTargetsStillWork() throws Exception {
        prepareFixture();
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = projectId("Deploy concurrency project");
        String path = deployPath(projectId);
        long development = targetId(projectId, "DEVELOPMENT");
        String config = configId(projectId, ".env");

        // The first submission queues; a replay of the same key is answered even while the target is busy.
        HttpResponse<String> accepted = send(bob, path, request(development, "v1.0.0", config), "busy-1", "\"0\"");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        String jobId = bob.tree(accepted).path("jobId").asText();

        HttpResponse<String> replay = send(bob, path, request(development, "v1.0.0", config), "busy-1", "\"0\"");
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
        assertThat(bob.tree(replay).path("jobId").asText()).isEqualTo(jobId);

        // A new submission for the same target is refused while the queued deployment is in flight.
        bob.problem(send(bob, path, request(development, "v1.1.0", config), "busy-2", "\"0\""), 409, "TARGET_BUSY");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deployments WHERE target_id = ?", Integer.class,
                development)).isEqualTo(1);

        // Another target of the same project is not affected by the busy one.
        insertTarget(projectId, "STAGING", version(projectId, "deploy-build"), version(projectId, "deploy-start"));
        long staging = targetId(projectId, "STAGING");
        HttpResponse<String> otherTarget = send(bob, path, request(staging, "v1.0.0", config), "busy-3", "\"0\"");
        assertThat(otherTarget.statusCode()).as(otherTarget.body()).isEqualTo(202);

        // Once the deployment reaches a terminal state, the target accepts a new submission again.
        long firstJob = Long.parseLong(jobId);
        jdbc.update("UPDATE execution_jobs SET status = 'SUCCEEDED', finished_at = CURRENT_TIMESTAMP(6) "
                + "WHERE id = ?", firstJob);
        jdbc.update("UPDATE deployments SET status = 'SUCCEEDED', finished_at = CURRENT_TIMESTAMP(6) "
                + "WHERE job_id = ?", firstJob);
        HttpResponse<String> recovered = send(bob, path, request(development, "v1.1.0", config), "busy-4", "\"0\"");
        assertThat(recovered.statusCode()).as(recovered.body()).isEqualTo(202);
    }

    @Test
    @Order(2)
    void aTargetHeldByTheExecutionLeaseIsRefusedEvenWithoutAnActiveDeployment() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = projectId("Deploy concurrency project");
        String path = deployPath(projectId);
        long development = targetId(projectId, "DEVELOPMENT");
        String config = configId(projectId, ".env");
        cleanSlate();

        // Nothing is active: the only thing that will block the next submission is the execution lease.
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM deployments
                WHERE target_id = ? AND status IN ('QUEUED', 'BUILDING', 'STARTING', 'VERIFYING')
                """, Integer.class, development)).isZero();
        long leaseJob = insertLeasedJob(projectId, development, config);
        jdbc.update("UPDATE deployment_targets SET active_job_id = ? WHERE id = ?", leaseJob, development);

        long before = jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'DEPLOY'", Long.class);
        bob.problem(send(bob, path, request(development, "v1.0.0", config), "lease-1", "\"0\""), 409, "TARGET_BUSY");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'DEPLOY'", Long.class))
                .isEqualTo(before);

        // Releasing the lease lets the same submission through.
        jdbc.update("UPDATE deployment_targets SET active_job_id = NULL WHERE id = ?", development);
        HttpResponse<String> accepted = send(bob, path, request(development, "v1.0.0", config), "lease-2", "\"0\"");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
    }

    @Test
    @Order(3)
    void twoConcurrentSubmissionsOfOneTargetProduceExactlyOneAccepted() throws Exception {
        HttpBrowser first = login("bob", USER_PASSWORD);
        HttpBrowser second = login("bob", USER_PASSWORD);
        long projectId = projectId("Deploy concurrency project");
        String path = deployPath(projectId);
        long development = targetId(projectId, "DEVELOPMENT");
        String config = configId(projectId, ".env");
        cleanSlate();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM deployments WHERE target_id = ? AND status = 'QUEUED'
                """, Integer.class, development)).isZero();

        CyclicBarrier start = new CyclicBarrier(2);
        List<HttpResponse<String>> responses = new ArrayList<>();
        try (ExecutorService clients = Executors.newFixedThreadPool(2)) {
            Callable<HttpResponse<String>> sendFirst = () -> {
                start.await(10, TimeUnit.SECONDS);
                return send(first, path, request(development, "v1.0.0", config), "race-1", "\"0\"");
            };
            Callable<HttpResponse<String>> sendSecond = () -> {
                start.await(10, TimeUnit.SECONDS);
                return send(second, path, request(development, "v1.1.0", config), "race-2", "\"0\"");
            };
            var a = clients.submit(sendFirst);
            var b = clients.submit(sendSecond);
            responses.add(a.get(30, TimeUnit.SECONDS));
            responses.add(b.get(30, TimeUnit.SECONDS));
        }

        assertThat(responses.stream().map(HttpResponse::statusCode).toList())
                .containsExactlyInAnyOrder(202, 409);
        HttpResponse<String> refused = responses.stream().filter(response -> response.statusCode() == 409)
                .findFirst().orElseThrow();
        assertThat(json.readTree(refused.body()).path("code").asText()).isEqualTo("TARGET_BUSY");
        HttpResponse<String> accepted = responses.stream().filter(response -> response.statusCode() == 202)
                .findFirst().orElseThrow();
        long acceptedJob = Long.parseLong(json.readTree(accepted.body()).path("jobId").asText());
        // Exactly one queued deployment exists for the target and it belongs to the accepted submission.
        assertThat(jdbc.queryForList("""
                SELECT job_id FROM deployments WHERE target_id = ? AND status = 'QUEUED'
                """, Long.class, development)).containsExactly(acceptedJob);
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Concurrency root', '/tmp/apphub-concurrency-root', SHA2('/tmp/apphub-concurrency-root', 256), ?)
                """, adminId());
        long project = insertProject("Deploy concurrency project", "deploy-concurrency");
        insertMember(project, "bob", "MAINTAINER", List.of("DEPLOY_NONPROD"));

        registerScript(admin, project, "deploy-build", "COMMAND", "DEPLOY");
        registerScript(admin, project, "deploy-start", "SERVICE", "DEPLOY");

        // The accepted registry pins the approved build/start versions for the project's DEVELOPMENT target.
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpResponse<String> saved = bob.json("PUT", "/api/v1/projects/" + project + "/targets",
                Map.of("items", List.of(item("DEVELOPMENT", version(project, "deploy-build"),
                        version(project, "deploy-start")))), bob.csrf(), "\"0\"");
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        createConfig(admin, project, ".env");
    }

    /** Puts every target and deployment back to rest so a test starts without in-flight work. */
    private void cleanSlate() {
        jdbc.update("UPDATE deployment_targets SET active_job_id = NULL");
        jdbc.update("""
                UPDATE deployments SET status = 'CANCELLED', finished_at = CURRENT_TIMESTAMP(6)
                WHERE status IN ('QUEUED', 'BUILDING', 'STARTING', 'VERIFYING')
                """);
    }

    /** A running DEPLOY job of another runner, so the target's execution lease is held without a deployment. */
    private long insertLeasedJob(long projectId, long targetId, String configVersionId) {
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('other-runner', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                ON DUPLICATE KEY UPDATE heartbeat_at = CURRENT_TIMESTAMP(6)
                """);
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, lease_owner, lease_generation,
                    lease_until, started_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'DEPLOY', 'RUNNING', '{}', ?, ?, 'lease-held', SHA2('lease', 256),
                    'trace-lease', 'other-runner', 1, DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 60 SECOND),
                    CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), targetId, version(projectId, "deploy-build"),
                version(projectId, "deploy-start"), Long.parseLong(configVersionId), userId("bob"),
                "project:" + projectId);
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private void registerScript(HttpBrowser admin, long projectId, String name, String kind, String category)
            throws Exception {
        HttpResponse<String> created = admin.json("POST", "/api/v1/projects/" + projectId + "/scripts",
                Map.of("name", name, "displayName", "Display " + name, "definition", Map.of(
                        "executable", "node", "argsTemplate", List.of("build.js"),
                        "parameterSchema", Map.of("type", "object", "properties", Map.of(),
                                "required", List.of(), "additionalProperties", false),
                        "cwdRelativePath", ".", "kind", kind, "sensitiveCategory", category, "timeoutSeconds", 60)),
                admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    }

    private Map<String, Object> item(String environment, long buildVersionId, long startVersionId) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("environment", environment);
        settings.put("driver", "LOCAL_PROCESS");
        settings.put("buildScriptVersionId", Long.toString(buildVersionId));
        settings.put("startScriptVersionId", Long.toString(startVersionId));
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

    private void createConfig(HttpBrowser admin, long projectId, String relativePath) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("relativePath", relativePath);
        body.put("baseVersion", 0);
        body.put("fields", Map.of("APP_PORT", Map.of("op", "set", "value", 8080)));
        body.put("secrets", Map.of());
        HttpResponse<String> created = admin.json("POST", "/api/v1/projects/" + projectId + "/config-versions",
                body, admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    }

    private void insertTarget(long projectId, String environment, long buildVersionId, long startVersionId) {
        jdbc.update("""
                INSERT INTO deployment_targets (project_id, environment, driver, build_script_version_id,
                    start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, version)
                VALUES (?, ?, 'LOCAL_PROCESS', ?, ?, 'dist', 8080, '/health', 30, 0)
                """, projectId, environment, buildVersionId, startVersionId);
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

    private long version(long projectId, String scriptName) {
        return jdbc.queryForObject("""
                SELECT v.id FROM script_versions v JOIN project_scripts s ON s.id = v.script_id
                WHERE v.project_id = ? AND s.name = ? ORDER BY v.version_no DESC LIMIT 1
                """, Long.class, projectId, scriptName);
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
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Concurrency root'", Long.class);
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

    private HttpBrowser login(String username, String password) throws Exception {
        HttpBrowser browser = browser();
        assertThat(browser.login(username, password).statusCode()).isEqualTo(200);
        return browser;
    }
}
