package dev.apphub.api.execution;

import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
 * Real stop submission over real HTTP and MySQL. The caller names only an instance: the project, the target
 * and the frozen payload are resolved from the stored row, so a stop can only ever name a registered instance
 * of an authorized project. A viewer is forbidden and an outsider cannot tell the instance exists; a 202 is a
 * queued stop, never a stopped process. Idempotent replays stay answerable as the originally accepted
 * submission, while new submissions are refused for an already stopped instance, a busy target or an
 * instance outside a registered target - the process identity check itself belongs to the runner.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StopInstanceHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path SNAPSHOTS = createDirectory("apphub-stop-snapshots");
    private static final Path SECRETS = createDirectory("apphub-stop-secrets");
    private static final String MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_stop_http_test")
            .withUsername("apphub_stop_http")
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
    void onlyAnOperatorQueuesAStopAndTheFrozenPayloadNamesExactlyTheInstance() throws Exception {
        prepareFixture();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpBrowser carol = login("carol", USER_PASSWORD);
        long projectId = sharedProjectId();
        long development = targetId(projectId, "DEVELOPMENT");
        long runningInstance = insertInstance(projectId, development, 123456L, "STARTING");
        long stoppedInstance = insertInstance(projectId, development, 234567L, "STOPPED");
        String path = stopPath(runningInstance);

        // Only an operator may stop; a viewer is forbidden and an outsider cannot tell the instance exists.
        alice.problem(send(alice.csrf(), alice, path, "alice-key-1"), 403, "FORBIDDEN");
        carol.problem(send(carol.csrf(), carol, path, "carol-key-1"), 404, "PROJECT_NOT_FOUND");

        // A missing or malformed key never reaches the queue.
        bob.problem(send(bob.csrf(), bob, path, null), 400, "INVALID_REQUEST");
        bob.problem(send(bob.csrf(), bob, path, "not a valid key!"), 400, "INVALID_REQUEST");

        // An unknown instance stays concealed.
        bob.problem(send(bob.csrf(), bob, stopPath(999999), "bob-key-unknown"), 404, "INSTANCE_NOT_FOUND");

        // A new stop of an instance already recorded stopped is a state conflict.
        bob.problem(send(bob.csrf(), bob, stopPath(stoppedInstance), "bob-key-stopped"),
                409, "INSTANCE_ALREADY_STOPPED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'STOP'",
                Integer.class)).isZero();

        // An accepted stop is a queued task that names the exact instance and claims no stopped process.
        HttpResponse<String> accepted = send(bob.csrf(), bob, path, "stop-ok-1");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        JsonNode task = bob.tree(accepted);
        assertThat(task.path("jobId").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(task.path("status").asText()).isEqualTo("QUEUED");
        assertThat(accepted.body()).doesNotContain("SUCCEEDED", "STOPPED");

        long jobId = Long.parseLong(task.path("jobId").asText());
        Map<String, Object> job = jdbc.queryForMap("""
                SELECT project_id, target_id, type, status, script_id, script_version_id, build_script_version_id,
                    start_script_version_id, config_version_id, idempotency_scope, idempotency_key, requested_by,
                    lease_owner, payload
                FROM execution_jobs WHERE id = ?
                """, jobId);
        assertThat(job).containsEntry("project_id", projectId).containsEntry("target_id", development)
                .containsEntry("type", "STOP").containsEntry("status", "QUEUED")
                .containsEntry("script_id", null).containsEntry("script_version_id", null)
                .containsEntry("build_script_version_id", null).containsEntry("start_script_version_id", null)
                .containsEntry("config_version_id", null)
                .containsEntry("idempotency_scope", "project:" + projectId)
                .containsEntry("idempotency_key", "stop-ok-1")
                .containsEntry("requested_by", userId("bob")).containsEntry("lease_owner", null);

        // The payload is the frozen exact instance: nothing a caller typed beyond naming the instance.
        JsonNode payload = json.readTree((String) job.get("payload"));
        assertThat(payload.size()).isEqualTo(1);
        assertThat(payload.path("instanceId").asText()).isEqualTo(Long.toString(runningInstance));

        // The queue decision is audited against the instance, not the target.
        Map<String, Object> queued = jdbc.queryForMap("""
                SELECT target_type, target_id, outcome FROM audit_events
                WHERE project_id = ? AND action = 'STOP_QUEUE'
                """, projectId);
        assertThat(queued).containsEntry("target_type", "INSTANCE")
                .containsEntry("target_id", Long.toString(runningInstance)).containsEntry("outcome", "SUCCESS");

        // A replay with the same key returns the same task without a second job.
        HttpResponse<String> replay = send(bob.csrf(), bob, path, "stop-ok-1");
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
        assertThat(bob.tree(replay).path("jobId").asText()).isEqualTo(Long.toString(jobId));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'STOP'",
                Integer.class)).isEqualTo(1);

        // The same key for a different instance is a conflict, never a silent second stop.
        long otherInstance = insertInstance(projectId, development, 345678L, "STARTING");
        bob.problem(send(bob.csrf(), bob, stopPath(otherInstance), "stop-ok-1"),
                409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'STOP'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @Order(2)
    void anAcceptedStopStaysAnswerableByReplayAfterTheInstanceIsRecordedStopped() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProjectId();
        long development = targetId(projectId, "DEVELOPMENT");
        long instance = insertInstance(projectId, development, 456789L, "STARTING");
        String path = stopPath(instance);

        // The stop is accepted and queued...
        HttpResponse<String> accepted = send(bob.csrf(), bob, path, "stop-replay-key");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        long jobId = Long.parseLong(bob.tree(accepted).path("jobId").asText());

        // ...and the runner later records the instance stopped while the queue row already exists.
        jdbc.update("UPDATE service_instances SET desired_state = 'STOPPED', status = 'STOPPED' WHERE id = ?",
                instance);

        // The replay still names the originally accepted submission instead of turning into a conflict.
        HttpResponse<String> replay = send(bob.csrf(), bob, path, "stop-replay-key");
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
        assertThat(bob.tree(replay).path("jobId").asText()).isEqualTo(Long.toString(jobId));

        // A new submission under a fresh key is refused: the requested state already holds.
        bob.problem(send(bob.csrf(), bob, path, "stop-replay-key-2"), 409, "INSTANCE_ALREADY_STOPPED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'STOP'",
                Integer.class)).isEqualTo(2);
    }

    @Test
    @Order(3)
    void aBusyTargetRefusesANewStopWhileAnExecutionLeaseOrAQueueSlotIsHeld() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProjectId();
        long development = targetId(projectId, "DEVELOPMENT");
        long instance = insertInstance(projectId, development, 567890L, "STARTING");
        String path = stopPath(instance);

        // A runner holds the target's execution lease: the target row carries the active job.
        long holderJob = insertHolderJob(projectId, development);
        jdbc.update("UPDATE deployment_targets SET active_job_id = ? WHERE id = ?", holderJob, development);
        bob.problem(send(bob.csrf(), bob, path, "stop-busy-1"), 409, "TARGET_BUSY");
        jdbc.update("UPDATE deployment_targets SET active_job_id = NULL WHERE id = ?", development);

        // No lease is taken yet, but an in-flight deployment still owns the pipeline slot; the stop must not
        // race a switchover that is about to start.
        long deployment = insertActiveDeployment(projectId, development);
        bob.problem(send(bob.csrf(), bob, path, "stop-busy-2"), 409, "TARGET_BUSY");
        jdbc.update("UPDATE deployments SET status = 'FAILED' WHERE id = ?", deployment);

        // Both refusals happened before anything was queued.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'STOP'",
                Integer.class)).isEqualTo(2);
    }

    @Test
    @Order(4)
    void anInstanceOutsideARegisteredTargetOfTheProjectIsNotStoppableHere() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = sharedProjectId();
        long instance = insertInstance(projectId, null, 678901L, "STARTING");

        // The execution lease could never guard an instance bound to no registered target of the project.
        bob.problem(send(bob.csrf(), bob, stopPath(instance), "stop-no-target"),
                409, "INSTANCE_NOT_STOPPABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'STOP'",
                Integer.class)).isEqualTo(2);
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        createUser(admin, "carol", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Stop root', '/tmp/apphub-stop-root', SHA2('/tmp/apphub-stop-root', 256), ?)
                """, adminId());
        long shared = insertProject("Stop project", "stop-project");
        insertMember(shared, "alice", "VIEWER");
        insertMember(shared, "bob", "OPERATOR");

        ScriptRef build = registerScript(admin, shared, "deploy-build", "COMMAND");
        ScriptRef start = registerScript(admin, shared, "deploy-start", "SERVICE");

        // The accepted registry pins the approved build/start versions for the shared project's development
        // target; only a registered target can carry an execution lease for a stop.
        HttpResponse<String> saved = admin.json("PUT", "/api/v1/projects/" + shared + "/targets",
                Map.of("items", List.of(item("DEVELOPMENT", build.versionId(), start.versionId()))),
                admin.csrf(), "\"0\"");
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);

        // The runner that once hosted instances; the schema pairs an instance with that real row.
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('api-stop-test', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
                """);
    }

    private ScriptRef registerScript(HttpBrowser admin, long projectId, String name, String kind) throws Exception {
        HttpResponse<String> created = admin.json("POST", "/api/v1/projects/" + projectId + "/scripts",
                Map.of("name", name, "displayName", "Display " + name, "definition", Map.of(
                        "executable", "node", "argsTemplate", List.of("build.js"),
                        "parameterSchema", Map.of("type", "object", "properties", Map.of(),
                                "required", List.of(), "additionalProperties", false),
                        "cwdRelativePath", ".", "kind", kind, "sensitiveCategory", "DEPLOY", "timeoutSeconds", 60)),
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

    private HttpResponse<String> send(HttpBrowser.Token token, HttpBrowser browser, String path,
                                      String idempotencyKey) throws Exception {
        return browser.send("POST", path, null, "", token, idempotencyKey, null);
    }

    /**
     * One instance row with its recorded process identity. The instance may sit outside a registered target
     * (targetId null, a legacy or detached row), but its deployment job always references the registered
     * development target: the schema pairs every instance with a real deployment job.
     */
    private long insertInstance(long projectId, Long targetId, Long pid, String status) {
        long jobTargetId = targetId == null ? targetId(projectId, "DEVELOPMENT") : targetId;
        long jobId = insertDeployJob(projectId, jobTargetId);
        Instant startedAt = Instant.now().minus(30, ChronoUnit.MINUTES);
        jdbc.update("""
                INSERT INTO service_instances (project_id, target_id, job_id, runner_id, execution_token, pid,
                    process_started_at, host_boot_id, process_group_id, run_as, desired_state, status, port,
                    observed_at, health_status, version)
                VALUES (?, ?, ?, (SELECT id FROM runner_instances WHERE identity_key = 'api-stop-test'), ?, ?, ?, ?,
                    ?, 'tester', 'RUNNING', ?, (SELECT port FROM deployment_targets WHERE id = ?),
                    CURRENT_TIMESTAMP(6), 'UNKNOWN', 0)
                """, projectId, targetId, jobId, "token-" + System.nanoTime(), pid,
                pid == null ? null : Timestamp.from(startedAt), pid == null ? null : "stop-boot", pid, status,
                targetId);
        return jdbc.queryForObject("SELECT MAX(id) FROM service_instances", Long.class);
    }

    /** One succeeded deployment job row, because an instance may only reference a real deployment job. */
    private long insertDeployJob(long projectId, long targetId) {
        long buildVersionId = scriptVersion(projectId, "deploy-build");
        long startVersionId = scriptVersion(projectId, "deploy-start");
        long configVersionId = insertConfigVersion(projectId);
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, build_script_version_id,
                    start_script_version_id, config_version_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'DEPLOY', 'SUCCEEDED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-stop',
                    CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), targetId, buildVersionId, startVersionId, configVersionId, userId("bob"),
                "project:" + projectId, "deploy-" + System.nanoTime(), "instance-job");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    /** A live execution holding the target: RUNNING, leased by a registered runner into the future. */
    private long insertHolderJob(long projectId, long targetId) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, target_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, lease_owner, lease_until, trace_id,
                    created_at)
                VALUES (?, ?, ?, 'HEALTH_CHECK', 'RUNNING', '{}', ?, ?, ?, SHA2(?, 256), 'api-stop-test',
                    DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 60 SECOND), 'trace-stop', CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), targetId, userId("bob"), "project:" + projectId,
                "holder-" + System.nanoTime(), "holder");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    /** An in-flight deployment that owns the target's pipeline slot before any runner lease exists. */
    private long insertActiveDeployment(long projectId, long targetId) {
        long jobId = insertDeployJob(projectId, targetId);
        long configVersionId = insertConfigVersion(projectId);
        jdbc.update("""
                INSERT INTO deployments (project_id, target_id, job_id, config_version_id, operation, status,
                    requested_by, created_at)
                VALUES (?, ?, ?, ?, 'DEPLOY', 'QUEUED', ?, CURRENT_TIMESTAMP(6))
                """, projectId, targetId, jobId, configVersionId, userId("bob"));
        return jdbc.queryForObject("SELECT MAX(id) FROM deployments", Long.class);
    }

    /** The immutable configuration version of the project, created once and reused by every fixture job. */
    private long insertConfigVersion(long projectId) {
        List<Long> existing = jdbc.queryForList(
                "SELECT current_version_id FROM project_configs WHERE project_id = ? AND relative_path = '.env'",
                Long.class, projectId);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        jdbc.update("""
                INSERT INTO project_configs (project_id, relative_path, path_hash, version)
                VALUES (?, '.env', SHA2('.env', 256), 0)
                """, projectId);
        long configId = jdbc.queryForObject("SELECT id FROM project_configs WHERE project_id = ?", Long.class,
                projectId);
        jdbc.update("""
                INSERT INTO config_versions (project_id, config_id, version_no, content_digest, storage_key,
                    created_by, created_at)
                VALUES (?, ?, 1, SHA2('content', 256), 'k', ?, CURRENT_TIMESTAMP(6))
                """, projectId, configId, userId("bob"));
        long versionId = jdbc.queryForObject("SELECT id FROM config_versions WHERE project_id = ? AND config_id = ?",
                Long.class, projectId, configId);
        jdbc.update("UPDATE project_configs SET current_version_id = ?, version = version + 1 WHERE id = ?",
                versionId, configId);
        return versionId;
    }

    private long scriptVersion(long projectId, String scriptName) {
        return jdbc.queryForObject("""
                SELECT v.id FROM script_versions v JOIN project_scripts s ON s.id = v.script_id
                WHERE v.project_id = ? AND s.name = ? ORDER BY v.version_no DESC LIMIT 1
                """, Long.class, projectId, scriptName);
    }

    private void insertMember(long projectId, String username, String role) {
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, ?)",
                projectId, userId(username), role);
    }

    private String stopPath(long instanceId) {
        return "/api/v1/instances/" + instanceId + "/stop";
    }

    private long targetId(long projectId, String environment) {
        return jdbc.queryForObject("SELECT id FROM deployment_targets WHERE project_id = ? AND environment = ?",
                Long.class, projectId, environment);
    }

    private long sharedProjectId() {
        return projectId("Stop project");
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
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Stop root'", Long.class);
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
