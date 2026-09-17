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
 * Real probe submission and instance observation over real HTTP and MySQL. The submission names only a
 * registered target: the approved destination (port, path, timeout) is frozen on the queued task, a viewer
 * is forbidden and an outsider sees nothing, and a 202 is a queued probe, never a health verdict. Instance
 * reads show desired state, observed lifecycle and health separately; stale evidence degrades to UNKNOWN
 * while the recorded error stays visible (the window boundary itself is enforced both ways), and process
 * identities never leave the database.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100",
        "apphub.health.stale-after-seconds=60"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HealthCheckHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path SNAPSHOTS = createDirectory("apphub-health-snapshots");
    private static final Path SECRETS = createDirectory("apphub-health-secrets");
    private static final String MASTER_KEY =
            Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_health_test")
            .withUsername("apphub_health")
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
    void onlyAnOperatorQueuesAProbeAndTheTaskFreezesTheRegistryDestination() throws Exception {
        prepareFixture();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        HttpBrowser carol = login("carol", USER_PASSWORD);
        long projectId = sharedProjectId();
        long development = targetId(projectId, "DEVELOPMENT");
        String path = healthChecksPath(development);

        // Only an operator may probe; a viewer is forbidden and an outsider cannot see the target's project.
        alice.problem(send(alice.csrf(), alice, path, "alice-key-1"), 403, "FORBIDDEN");
        carol.problem(send(carol.csrf(), carol, path, "carol-key-1"), 404, "PROJECT_NOT_FOUND");

        // A missing or malformed key never reaches the queue.
        bob.problem(send(bob.csrf(), bob, path, null), 400, "INVALID_REQUEST");
        bob.problem(send(bob.csrf(), bob, path, "not a valid key!"), 400, "INVALID_REQUEST");

        // An unknown target stays concealed, and the reserved container driver is refused here as well.
        bob.problem(send(bob.csrf(), bob, healthChecksPath(999999), "bob-key-unknown"),
                404, "TARGET_NOT_FOUND");
        long staging = targetId(projectId, "STAGING");
        bob.problem(send(bob.csrf(), bob, healthChecksPath(staging), "bob-key-container"),
                400, "UNSUPPORTED_DRIVER");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'HEALTH_CHECK'",
                Integer.class)).isZero();

        // An accepted probe is a queued task that stays QUEUED and claims no health at all.
        HttpResponse<String> accepted = send(bob.csrf(), bob, path, "health-ok-1");
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        JsonNode task = bob.tree(accepted);
        assertThat(task.path("jobId").asText()).matches("[1-9][0-9]{0,18}");
        assertThat(task.path("status").asText()).isEqualTo("QUEUED");
        assertThat(accepted.body()).doesNotContain("SUCCEEDED", "UP", "DOWN");

        long jobId = Long.parseLong(task.path("jobId").asText());
        Map<String, Object> job = jdbc.queryForMap("""
                SELECT project_id, target_id, type, status, script_id, script_version_id, build_script_version_id,
                    start_script_version_id, config_version_id, idempotency_scope, idempotency_key, requested_by,
                    lease_owner, payload
                FROM execution_jobs WHERE id = ?
                """, jobId);
        assertThat(job).containsEntry("project_id", projectId).containsEntry("target_id", development)
                .containsEntry("type", "HEALTH_CHECK").containsEntry("status", "QUEUED")
                .containsEntry("script_id", null).containsEntry("script_version_id", null)
                .containsEntry("build_script_version_id", null).containsEntry("start_script_version_id", null)
                .containsEntry("config_version_id", null)
                .containsEntry("idempotency_scope", "project:" + projectId)
                .containsEntry("idempotency_key", "health-ok-1")
                .containsEntry("requested_by", userId("bob")).containsEntry("lease_owner", null);

        // The payload is the frozen approved destination: nothing a caller could have typed itself.
        JsonNode payload = json.readTree((String) job.get("payload"));
        assertThat(payload.path("targetId").asText()).isEqualTo(Long.toString(development));
        assertThat(payload.path("port").asInt()).isEqualTo(8080);
        assertThat(payload.path("healthPath").asText()).isEqualTo("/health");
        assertThat(payload.path("healthTimeoutSeconds").asInt()).isEqualTo(30);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_events WHERE project_id = ? AND action = 'HEALTH_CHECK_QUEUE'
                """, Integer.class, projectId)).isEqualTo(1);

        // A replay with the same key and target returns the same task without a second job.
        HttpResponse<String> replay = send(bob.csrf(), bob, path, "health-ok-1");
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(202);
        assertThat(bob.tree(replay).path("jobId").asText()).isEqualTo(Long.toString(jobId));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'HEALTH_CHECK'",
                Integer.class)).isEqualTo(1);

        // The same key for a different destination is a conflict, never a silent second probe.
        long production = targetId(projectId, "PRODUCTION");
        bob.problem(send(bob.csrf(), bob, healthChecksPath(production), "health-ok-1"),
                409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'HEALTH_CHECK'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @Order(2)
    void instancesPresentTheRealObservationAndStaleEvidenceStopsClaimingHealth() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser carol = login("carol", USER_PASSWORD);
        long projectId = sharedProjectId();
        long development = targetId(projectId, "DEVELOPMENT");
        long production = targetId(projectId, "PRODUCTION");
        String path = instancesPath(projectId);

        // Real runner outcomes recorded in MySQL: a recent measurement, a real loss that has gone stale, a
        // refused connection, and a stale success that must not keep looking healthy.
        long upInstance = insertInstance(projectId, development, 123456L, Instant.now().minus(1, ChronoUnit.HOURS),
                "boot-secret-a", "RUNNING", "UP", Instant.now(), 12L, null);
        long failedInstance = insertInstance(projectId, development, 234567L, Instant.now().minus(4, ChronoUnit.HOURS),
                "boot-secret-b", "FAILED", "DOWN", Instant.now().minus(2, ChronoUnit.HOURS), 5L, "PROCESS_EXITED");
        long refusedInstance = insertInstance(projectId, production, 345678L, Instant.now().minus(2, ChronoUnit.HOURS),
                "boot-secret-c", "RUNNING", "DOWN", Instant.now(), 30L, "CONNECTION_REFUSED");
        long staleUpInstance = insertInstance(projectId, production, 456789L, Instant.now().minus(6, ChronoUnit.HOURS),
                "boot-secret-d", "STARTING", "UP", Instant.now().minus(3, ChronoUnit.HOURS), 7L, null);

        // A viewer reads observations; an outsider cannot tell the project exists.
        carol.problem(carol.get(instancesPath(projectId)), 404, "PROJECT_NOT_FOUND");
        HttpResponse<String> listed = alice.get(path);
        assertThat(listed.statusCode()).as(listed.body()).isEqualTo(200);
        JsonNode page = alice.tree(listed);
        assertThat(page.path("total").asLong()).isEqualTo(4);
        JsonNode items = page.path("items");
        assertThat(items.size()).isEqualTo(4);

        // Newest first; every row carries the separate lifecycle, desired state and health observations.
        JsonNode staleUp = items.get(0);
        assertThat(staleUp.path("instanceId").asText()).isEqualTo(Long.toString(staleUpInstance));
        assertThat(staleUp.path("targetId").asText()).isEqualTo(Long.toString(production));
        assertThat(staleUp.path("startedBy").asText()).isEqualTo(Long.toString(userId("bob")));
        assertThat(staleUp.path("status").asText()).isEqualTo("STARTING");
        assertThat(staleUp.path("desiredState").asText()).isEqualTo("RUNNING");
        assertThat(staleUp.path("startedAt").asText()).endsWith("Z");
        assertThat(staleUp.path("lastObservedAt").asText()).endsWith("Z");
        // A stale UP is never presented as healthy, but the recorded measurement stays visible.
        assertThat(staleUp.path("health").path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(staleUp.path("health").path("checkedAt").asText()).endsWith("Z");
        assertThat(staleUp.path("health").path("latencyMs").asLong()).isEqualTo(7);

        JsonNode refused = items.get(1);
        assertThat(refused.path("instanceId").asText()).isEqualTo(Long.toString(refusedInstance));
        assertThat(refused.path("health").path("status").asText()).isEqualTo("DOWN");
        assertThat(refused.path("health").path("errorCode").asText()).isEqualTo("CONNECTION_REFUSED");
        assertThat(refused.path("health").path("latencyMs").asLong()).isEqualTo(30);

        // A real process loss stays accountable even after it goes stale: the error code survives.
        JsonNode failed = items.get(2);
        assertThat(failed.path("instanceId").asText()).isEqualTo(Long.toString(failedInstance));
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.path("health").path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(failed.path("health").path("errorCode").asText()).isEqualTo("PROCESS_EXITED");
        assertThat(failed.path("health").path("latencyMs").asLong()).isEqualTo(5);

        JsonNode recentUp = items.get(3);
        assertThat(recentUp.path("instanceId").asText()).isEqualTo(Long.toString(upInstance));
        assertThat(recentUp.path("status").asText()).isEqualTo("RUNNING");
        assertThat(recentUp.path("port").asInt()).isEqualTo(8080);
        assertThat(recentUp.path("health").path("status").asText()).isEqualTo("UP");
        assertThat(recentUp.path("health").path("latencyMs").asLong()).isEqualTo(12);
        assertThat(recentUp.path("health").path("errorCode").isNull()).isTrue();
        assertThat(recentUp.path("version").asLong()).isZero();

        // Process identities, execution tokens and host boot identifiers never leave the database.
        for (JsonNode item : items) {
            assertThat(item.has("executionToken")).isFalse();
            assertThat(item.has("hostBootId")).isFalse();
            assertThat(item.has("pid")).isFalse();
        }
        assertThat(listed.body()).doesNotContain("boot-secret-", "token-");
    }

    @Test
    @Order(3)
    void paginationAndTargetHealthSurfaceTheNewestRealMeasurement() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        long projectId = sharedProjectId();
        String path = instancesPath(projectId);

        // Bounded pages stay ordered, and an out-of-range page is an empty window, not an error.
        HttpResponse<String> firstPage = alice.get(path + "?page=0&size=2");
        assertThat(firstPage.statusCode()).as(firstPage.body()).isEqualTo(200);
        JsonNode first = alice.tree(firstPage);
        assertThat(first.path("page").asInt()).isZero();
        assertThat(first.path("size").asInt()).isEqualTo(2);
        assertThat(first.path("total").asLong()).isEqualTo(4);
        assertThat(first.path("items").size()).isEqualTo(2);
        JsonNode second = alice.tree(alice.get(path + "?page=1&size=2"));
        assertThat(second.path("items").size()).isEqualTo(2);
        JsonNode beyond = alice.tree(alice.get(path + "?page=9&size=2"));
        assertThat(beyond.path("total").asLong()).isEqualTo(4);
        assertThat(beyond.path("items").size()).isZero();

        // Invalid pagination is rejected instead of being silently clamped.
        alice.problem(alice.get(path + "?size=101"), 400, "INVALID_REQUEST");
        alice.problem(alice.get(path + "?size=0"), 400, "INVALID_REQUEST");
        alice.problem(alice.get(path + "?page=-1"), 400, "INVALID_REQUEST");

        // Target views surface the newest real measurement per target, or UNKNOWN when there is none.
        HttpResponse<String> targets = alice.get("/api/v1/projects/" + projectId + "/targets");
        assertThat(targets.statusCode()).as(targets.body()).isEqualTo(200);
        JsonNode items = alice.tree(targets).path("items");
        assertThat(items.size()).isEqualTo(3);
        JsonNode development = targetByEnvironment(items, "DEVELOPMENT");
        assertThat(development.path("health").path("status").asText()).isEqualTo("UP");
        assertThat(development.path("health").path("checkedAt").asText()).endsWith("Z");
        assertThat(development.path("health").path("latencyMs").asLong()).isEqualTo(12);
        JsonNode production = targetByEnvironment(items, "PRODUCTION");
        assertThat(production.path("health").path("status").asText()).isEqualTo("DOWN");
        assertThat(production.path("health").path("errorCode").asText()).isEqualTo("CONNECTION_REFUSED");
        JsonNode staging = targetByEnvironment(items, "STAGING");
        assertThat(staging.path("health").path("status").asText()).isEqualTo("UNKNOWN");
        assertThat(staging.path("health").path("checkedAt").isNull()).isTrue();
        assertThat(targets.body()).doesNotContain("boot-secret-", "token-");
    }

    @Test
    @Order(4)
    void aMeasurementInsideTheStalenessWindowStaysAndPastTheBoundaryItDegrades() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);
        long projectId = sharedProjectId();
        long development = targetId(projectId, "DEVELOPMENT");

        // The configured window is 60s. 58s is inside the budget (still UP) and 62s is past it (UNKNOWN);
        // two seconds of headroom on each side keeps the boundary assertion robust against test runtime.
        long fresh = insertInstance(projectId, development, 567890L, Instant.now().minus(30, ChronoUnit.MINUTES),
                "boot-secret-e", "RUNNING", "UP", Instant.now().minus(58, ChronoUnit.SECONDS), 4L, null);
        long stale = insertInstance(projectId, development, 678901L, Instant.now().minus(30, ChronoUnit.MINUTES),
                "boot-secret-f", "RUNNING", "UP", Instant.now().minus(62, ChronoUnit.SECONDS), 4L, null);

        HttpResponse<String> listed = alice.get(instancesPath(projectId) + "?page=0&size=20");
        assertThat(listed.statusCode()).as(listed.body()).isEqualTo(200);
        JsonNode items = alice.tree(listed).path("items");
        JsonNode freshItem = itemById(items, fresh);
        JsonNode staleItem = itemById(items, stale);

        assertThat(freshItem.path("health").path("status").asText()).isEqualTo("UP");
        assertThat(staleItem.path("health").path("status").asText()).isEqualTo("UNKNOWN");
        // The stale measurement itself stays visible; only the health claim degrades.
        assertThat(staleItem.path("health").path("checkedAt").asText()).endsWith("Z");
        assertThat(staleItem.path("health").path("latencyMs").asLong()).isEqualTo(4);
    }

    private JsonNode itemById(JsonNode items, long instanceId) {
        for (JsonNode item : items) {
            if (Long.toString(instanceId).equals(item.path("instanceId").asText())) {
                return item;
            }
        }
        throw new IllegalStateException("No instance " + instanceId);
    }

    private JsonNode targetByEnvironment(JsonNode items, String environment) {
        for (JsonNode item : items) {
            if (environment.equals(item.path("environment").asText())) {
                return item;
            }
        }
        throw new IllegalStateException("No target for " + environment);
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        createUser(admin, "carol", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Health root', '/tmp/apphub-health-root', SHA2('/tmp/apphub-health-root', 256), ?)
                """, adminId());
        long shared = insertProject("Health project", "health-project");
        insertProject("Hidden health project", "hidden-health-project");
        insertMember(shared, "alice", "VIEWER");
        insertMember(shared, "bob", "OPERATOR");

        ScriptRef build = registerScript(admin, shared, "deploy-build", "COMMAND");
        ScriptRef start = registerScript(admin, shared, "deploy-start", "SERVICE");

        // The accepted registry pins the approved build/start versions for the shared project's development
        // target; the reserved-driver and production targets can only exist in the database.
        HttpResponse<String> saved = admin.json("PUT", "/api/v1/projects/" + shared + "/targets",
                Map.of("items", List.of(item("DEVELOPMENT", build.versionId(), start.versionId()))),
                admin.csrf(), "\"0\"");
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        insertTarget(shared, "STAGING", "CONTAINER", build.id(), start.id());
        insertTarget(shared, "PRODUCTION", "LOCAL_PROCESS", build.id(), start.id());

        // The deployment job that once created instances; the schema pairs an instance with that real row.
        jdbc.update("""
                INSERT INTO runner_instances (identity_key, generation, started_at, heartbeat_at, status)
                VALUES ('api-health-test', 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6), 'RUNNING')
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

    private long insertInstance(long projectId, long targetId, Long pid, Instant startedAt, String hostBootId,
                                String status, String healthStatus, Instant checkedAt, Long latencyMs,
                                String errorCode) {
        long jobId = insertDeployJob(projectId, targetId);
        Instant observedAt = Instant.now().minus(5, ChronoUnit.MINUTES);
        jdbc.update("""
                INSERT INTO service_instances (project_id, target_id, job_id, runner_id, execution_token, pid,
                    process_started_at, host_boot_id, process_group_id, run_as, desired_state, status, port,
                    observed_at, health_status, health_checked_at, health_latency_ms, health_error_code, version)
                VALUES (?, ?, ?, (SELECT id FROM runner_instances WHERE identity_key = 'api-health-test'), ?, ?, ?, ?,
                    ?, 'tester', 'RUNNING', ?, (SELECT port FROM deployment_targets WHERE id = ?), ?, ?, ?, ?, ?, 0)
                """, projectId, targetId, jobId, "token-" + System.nanoTime(), pid,
                pid == null ? null : Timestamp.from(startedAt), hostBootId, pid, status, targetId,
                Timestamp.from(observedAt), healthStatus,
                checkedAt == null ? null : Timestamp.from(checkedAt), latencyMs, errorCode);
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
                VALUES (?, ?, ?, ?, ?, ?, 'DEPLOY', 'SUCCEEDED', '{}', ?, ?, ?, SHA2(?, 256), 'trace-health',
                    CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), targetId, buildVersionId, startVersionId, configVersionId, userId("bob"),
                "project:" + projectId, "deploy-" + System.nanoTime(), "instance-job");
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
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

    private void insertTarget(long projectId, String environment, String driver, long buildVersionId,
                              long startVersionId) {
        jdbc.update("""
                INSERT INTO deployment_targets (project_id, environment, driver, build_script_version_id,
                    start_script_version_id, artifact_path, port, health_path, health_timeout_seconds, version)
                VALUES (?, ?, ?, ?, ?, 'dist', 8080, '/health', 30, 0)
                """, projectId, environment, driver, buildVersionId, startVersionId);
    }

    private void insertMember(long projectId, String username, String role) {
        jdbc.update("INSERT INTO project_members (project_id, user_id, project_role) VALUES (?, ?, ?)",
                projectId, userId(username), role);
    }

    private String healthChecksPath(long targetId) {
        return "/api/v1/targets/" + targetId + "/health-checks";
    }

    private String instancesPath(long projectId) {
        return "/api/v1/projects/" + projectId + "/instances";
    }

    private long targetId(long projectId, String environment) {
        return jdbc.queryForObject("SELECT id FROM deployment_targets WHERE project_id = ? AND environment = ?",
                Long.class, projectId, environment);
    }

    private long sharedProjectId() {
        return projectId("Health project");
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
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Health root'", Long.class);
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
