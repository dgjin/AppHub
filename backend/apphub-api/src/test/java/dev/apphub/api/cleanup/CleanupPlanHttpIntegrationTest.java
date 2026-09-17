package dev.apphub.api.cleanup;

import dev.apphub.apitest.HttpBrowser;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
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
 * Cleanup planning over real HTTP and files: only allowlisted cache names can be targeted, measurement
 * failures stay explicit, the frozen plan is immutable, and one plan can be consumed exactly once.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100",
        "apphub.cleanup.plan-ttl-seconds=3"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CleanupPlanHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final Path BASE = prepareTree();
    private static final Path PROJECT = BASE.resolve("cleanup-project");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_cleanup_test")
            .withUsername("apphub_cleanup")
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

    private static Path prepareTree() {
        try {
            Path base = Files.createTempDirectory("apphub-cleanup-base").toRealPath();
            Path project = Files.createDirectories(base.resolve("cleanup-project"));
            Files.createDirectories(project.resolve("node_modules/pkg"));
            Files.writeString(project.resolve("node_modules/pkg/index.js"), "console.log('x');\n");
            Files.createDirectories(project.resolve("dist"));
            Files.writeString(project.resolve("dist/app.js"), "a".repeat(2_048));
            Files.createDirectories(project.resolve("coverage"));
            Path outside = Files.createDirectories(base.resolve("outside"));
            Files.writeString(outside.resolve("keep.txt"), "outside\n");
            Files.createSymbolicLink(project.resolve("build"), outside);
            Path unreadable = Files.createDirectories(project.resolve("target"));
            Files.writeString(unreadable.resolve("hidden.txt"), "hidden\n");
            Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("---------"));
            Files.createDirectories(project.resolve(".git/objects"));
            return base;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare the cleanup tree", failure);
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
    void onlyAllowlistedTargetsAreMeasuredAndFailuresStayExplicit() throws Exception {
        HttpBrowser admin = admin();
        prepareFixtures(admin);
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = projectId();
        String path = "/api/v1/projects/" + projectId + "/cleanup-plans";

        alice.problem(alice.json("POST", path, Map.of("targets", List.of("dist")), alice.csrf()),
                403, "FORBIDDEN");
        bob.problem(bob.json("POST", path, Map.of("targets", List.of()), bob.csrf()), 400, "INVALID_REQUEST");
        bob.problem(bob.json("POST", path, Map.of("targets", List.of("etc")), bob.csrf()), 400, "INVALID_REQUEST");
        bob.problem(bob.json("POST", path, Map.of("targets", List.of("../outside")), bob.csrf()),
                400, "INVALID_REQUEST");
        // A non-allowlisted identifier such as .git is rejected outright rather than silently ignored.
        bob.problem(bob.json("POST", path, Map.of("targets", List.of(".git")), bob.csrf()), 400, "INVALID_REQUEST");
        bob.problem(bob.json("POST", path, Map.of("targets", List.of("dist", ".git")), bob.csrf()),
                400, "INVALID_REQUEST");

        HttpResponse<String> created = bob.json("POST", path,
                Map.of("targets", List.of("node_modules", "dist", "build", "target")), bob.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode plan = bob.tree(created);
        assertThat(plan.path("version").asText()).matches("sha256:[a-f0-9]{64}");
        List<String> targets = new ArrayList<>();
        plan.path("items").forEach(item -> targets.add(item.path("target").asText()));
        assertThat(targets).doesNotContain(".git");
        JsonNode nodeModules = item(plan, "node_modules");
        assertThat(nodeModules.path("stateDigest").asText()).matches("sha256:[a-f0-9]{64}");
        assertThat(nodeModules.path("estimatedBytes").asLong()).isPositive();
        assertThat(nodeModules.path("objectIdentity").asText()).startsWith("v1:");
        JsonNode dist = item(plan, "dist");
        assertThat(dist.path("estimatedBytes").asLong()).isEqualTo(2_048);
        // A symlinked cache directory and an unreadable one are reported, never counted as zero bytes.
        assertThat(item(plan, "build").path("errorCode").asText()).isEqualTo("SYMLINK_REFUSED");
        JsonNode failed = item(plan, "target");
        assertThat(failed.path("errorCode").asText()).isIn("MEASUREMENT_FAILED", "SCAN_FAILED");
        assertThat(failed.path("estimatedBytes").isNull()).isTrue();
        assertThat(plan.path("estimatedBytes").isNull()).isTrue();

        // A target with no match is a valid empty plan with a zero estimate.
        HttpResponse<String> empty = bob.json("POST", path, Map.of("targets", List.of("coverage")), bob.csrf());
        assertThat(empty.statusCode()).as(empty.body()).isEqualTo(201);
        JsonNode emptyPlan = bob.tree(empty);
        assertThat(emptyPlan.path("items").size()).isEqualTo(1);
        assertThat(emptyPlan.path("items").get(0).path("relativePath").asText()).isEqualTo("coverage");
        HttpResponse<String> absent = bob.json("POST", path, Map.of("targets", List.of("venv")), bob.csrf());
        assertThat(absent.statusCode()).as(absent.body()).isEqualTo(201);
        assertThat(bob.tree(absent).path("items")).isEmpty();
        assertThat(bob.tree(absent).path("estimatedBytes").asLong()).isZero();

        // The frozen inventory is immutable in the database itself.
        long planId = Long.parseLong(plan.path("planId").asText());
        assertThatThrownBy(() -> jdbc.update("UPDATE cleanup_plans SET estimated_bytes = 1 WHERE id = ?", planId))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM cleanup_plan_items WHERE plan_id = ?", planId))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    @Order(2)
    void confirmationIsCreatorBoundSingleUseAndExpiryAware() throws Exception {
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long projectId = projectId();
        String planPath = "/api/v1/projects/" + projectId + "/cleanup-plans";
        String confirmPath = "/api/v1/projects/" + projectId + "/cleanups";

        HttpResponse<String> created = bob.json("POST", planPath, Map.of("targets", List.of("node_modules")),
                bob.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode plan = bob.tree(created);
        String planId = plan.path("planId").asText();
        String version = plan.path("version").asText();
        assertThat(bob.get(planPath + "/" + planId).statusCode()).isEqualTo(200);

        // Only the creating actor may read or confirm; an administrator does not bypass this.
        HttpBrowser admin = admin();
        admin.problem(admin.get(planPath + "/" + planId), 404, "PLAN_NOT_FOUND");
        bob.problem(bob.send("POST", confirmPath, "application/json", json.writeValueAsString(
                Map.of("planId", planId, "version", "sha256:" + "ab".repeat(32))), bob.csrf(), "clean-wrong", null),
                409, "PLAN_VERSION_MISMATCH");
        bob.problem(bob.send("POST", confirmPath, "application/json",
                json.writeValueAsString(Map.of("planId", planId, "version", version)), bob.csrf(), null, null),
                400, "INVALID_REQUEST");

        HttpResponse<String> confirmed = bob.send("POST", confirmPath, "application/json",
                json.writeValueAsString(Map.of("planId", planId, "version", version)), bob.csrf(), "clean-1", null);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(202);
        String jobId = bob.tree(confirmed).path("jobId").asText();
        Map<String, Object> job = jdbc.queryForMap("""
                SELECT type, status, project_id, cleanup_plan_id FROM execution_jobs WHERE id = ?
                """, Long.parseLong(jobId));
        assertThat(job.get("type")).isEqualTo("CLEANUP");
        assertThat(job.get("cleanup_plan_id")).isNotNull();

        // The same key replays the original job; another key cannot consume the plan twice.
        HttpResponse<String> replay = bob.send("POST", confirmPath, "application/json",
                json.writeValueAsString(Map.of("planId", planId, "version", version)), bob.csrf(), "clean-1", null);
        assertThat(bob.tree(replay).path("jobId").asText()).isEqualTo(jobId);
        bob.problem(bob.send("POST", confirmPath, "application/json",
                json.writeValueAsString(Map.of("planId", planId, "version", version)), bob.csrf(), "clean-2", null),
                409, "PLAN_ALREADY_CONSUMED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'CLEANUP'",
                Integer.class)).isEqualTo(1);

        // Confirm is refused while the project has in-flight work, so the plan is made first and the
        // in-flight job is introduced afterwards.
        jdbc.update("UPDATE execution_jobs SET status = 'SUCCEEDED' WHERE id = ?", Long.parseLong(jobId));
        HttpResponse<String> freshPlan = bob.json("POST", planPath, Map.of("targets", List.of("coverage")),
                bob.csrf());
        assertThat(freshPlan.statusCode()).as(freshPlan.body()).isEqualTo(201);
        String fresh = bob.tree(freshPlan).path("planId").asText();
        String freshVersion = bob.tree(freshPlan).path("version").asText();
        jdbc.update("UPDATE execution_jobs SET status = 'QUEUED' WHERE id = ?", Long.parseLong(jobId));
        bob.problem(bob.send("POST", confirmPath, "application/json",
                json.writeValueAsString(Map.of("planId", fresh, "version", freshVersion)), bob.csrf(), "clean-3", null),
                409, "PROJECT_BUSY");
        jdbc.update("UPDATE execution_jobs SET status = 'SUCCEEDED' WHERE id = ?", Long.parseLong(jobId));

        // A plan that reported a measurement failure cannot be confirmed at all.
        String failedPlan = bob.tree(bob.json("POST", planPath, Map.of("targets", List.of("target")), bob.csrf()))
                .path("planId").asText();
        String failedVersion = bob.tree(bob.get(planPath + "/" + failedPlan)).path("version").asText();
        bob.problem(bob.send("POST", confirmPath, "application/json",
                json.writeValueAsString(Map.of("planId", failedPlan, "version", failedVersion)),
                bob.csrf(), "clean-4", null), 409, "PLAN_HAS_UNRESOLVED_ERRORS");

        // An expired plan requires a new preview.
        String expiring = bob.tree(bob.json("POST", planPath, Map.of("targets", List.of("coverage")), bob.csrf()))
                .path("planId").asText();
        String expiringVersion = bob.tree(bob.get(planPath + "/" + expiring)).path("version").asText();
        Thread.sleep(3_200);
        bob.problem(bob.send("POST", confirmPath, "application/json",
                json.writeValueAsString(Map.of("planId", expiring, "version", expiringVersion)),
                bob.csrf(), "clean-5", null), 409, "PLAN_EXPIRED");
    }

    private JsonNode item(JsonNode plan, String target) {
        for (JsonNode entry : plan.path("items")) {
            if (target.equals(entry.path("target").asText())) {
                return entry;
            }
        }
        throw new AssertionError("No item for target " + target + " in " + plan);
    }

    private void prepareFixtures(HttpBrowser admin) throws Exception {
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Cleanup root', ?, SHA2(?, 256), ?)
                """, BASE.toString(), BASE.toString(), userId("admin"));
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Cleanup root'", Long.class);
        long shared = insertProject(rootId, "Cleanup project", "cleanup-project");
        grant(admin, shared, "alice", "MAINTAINER", List.of());
        grant(admin, shared, "bob", "MAINTAINER", List.of("CLEANUP"));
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

    private long projectId() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Cleanup project'", Long.class);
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
