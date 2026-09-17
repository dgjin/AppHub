package dev.apphub.api.execution;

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
 * Task-state reads over real HTTP: filtering, paging and authorization are decided per row, a root scan stays
 * administrator-only, an unauthorized project is concealed as missing rather than refused, and the reported
 * status, exit code and trace id are the stored observations instead of a guessed outcome.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JobQueryHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_job_query_test")
            .withUsername("apphub_job_query")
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
    void theListScopesEveryRowToCurrentMembershipAndKeepsRootScansAdminOnly() throws Exception {
        prepareFixture();
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);

        // alice only sees the tasks of the project she belongs to, never the root scan or the hidden project.
        JsonNode page = alice.tree(alice.get("/api/v1/jobs"));
        assertThat(page.path("page").asInt()).isZero();
        assertThat(page.path("size").asInt()).isEqualTo(20);
        assertThat(page.path("total").asLong()).isEqualTo(2);
        assertThat(ids(page)).containsExactlyInAnyOrder(jobId("trace-query-queued"), jobId("trace-query-succeeded"));

        // bob belongs to no project at all, so even the count stays empty.
        JsonNode none = bob.tree(bob.get("/api/v1/jobs"));
        assertThat(none.path("total").asLong()).isZero();
        assertThat(none.path("items").size()).isZero();

        // The administrator additionally sees the root scan and the project nobody was added to.
        JsonNode everything = admin.tree(admin.get("/api/v1/jobs"));
        assertThat(everything.path("total").asLong()).isEqualTo(4);
        assertThat(ids(everything)).contains(jobId("trace-query-scan"), jobId("trace-query-hidden"));

        // Status filtering is applied to stored observations only.
        JsonNode queued = alice.tree(alice.get("/api/v1/jobs?status=QUEUED"));
        assertThat(queued.path("total").asLong()).isEqualTo(1);
        assertThat(ids(queued)).containsExactly(jobId("trace-query-queued"));

        JsonNode succeeded = alice.tree(alice.get("/api/v1/jobs?status=SUCCEEDED"));
        assertThat(succeeded.path("total").asLong()).isEqualTo(1);
        JsonNode observation = succeeded.path("items").get(0);
        assertThat(observation.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(observation.path("exitCode").asInt()).isZero();
        assertThat(observation.path("startedAt").isNull()).isFalse();
        assertThat(observation.path("finishedAt").isNull()).isFalse();

        // The running root scan is not observable for a non-admin even through a status filter.
        assertThat(alice.tree(alice.get("/api/v1/jobs?status=RUNNING")).path("total").asLong()).isZero();

        // Sorting on the exposed id and plain paging stay consistent windows of the same rows.
        JsonNode descending = alice.tree(alice.get("/api/v1/jobs?sort=id&direction=desc"));
        assertThat(descending.path("items").get(0).path("id").asLong()).isEqualTo(jobId("trace-query-succeeded"));
        JsonNode first = alice.tree(alice.get("/api/v1/jobs?sort=id&direction=asc&size=1&page=0"));
        JsonNode second = alice.tree(alice.get("/api/v1/jobs?sort=id&direction=asc&size=1&page=1"));
        assertThat(first.path("total").asLong()).isEqualTo(2);
        assertThat(first.path("items").size()).isEqualTo(1);
        assertThat(second.path("items").size()).isEqualTo(1);
        assertThat(first.path("items").get(0).path("id").asText())
                .isNotEqualTo(second.path("items").get(0).path("id").asText());

        // An unauthorized project is concealed as missing, not refused.
        bob.problem(bob.get("/api/v1/jobs?projectId=" + sharedProject()), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get("/api/v1/jobs?projectId=" + hiddenProject()), 404, "PROJECT_NOT_FOUND");
        anonymous().problem(anonymous().get("/api/v1/jobs"), 401, "UNAUTHENTICATED");
    }

    @Test
    @Order(2)
    void theDetailReportsStoredObservationsAndConcealsForeignWork() throws Exception {
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        HttpBrowser bob = login("bob", USER_PASSWORD);
        long queued = jobId("trace-query-queued");
        long succeeded = jobId("trace-query-succeeded");

        JsonNode task = alice.tree(alice.get("/api/v1/jobs/" + queued));
        assertThat(task.path("id").asLong()).isEqualTo(queued);
        assertThat(task.path("projectId").asLong()).isEqualTo(sharedProject());
        assertThat(task.path("type").asText()).isEqualTo("STOP");
        assertThat(task.path("status").asText()).isEqualTo("QUEUED");
        assertThat(task.path("requestedBy").asLong()).isEqualTo(userId("admin"));
        assertThat(task.path("traceId").asText()).isEqualTo("trace-query-queued");
        // Nothing is invented: unobserved fields stay null rather than fabricated.
        assertThat(task.path("startedAt").isNull()).isTrue();
        assertThat(task.path("finishedAt").isNull()).isTrue();
        assertThat(task.path("exitCode").isNull()).isTrue();
        assertThat(task.path("errorCode").isNull()).isTrue();

        JsonNode finished = alice.tree(alice.get("/api/v1/jobs/" + succeeded));
        assertThat(finished.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(finished.path("exitCode").asInt()).isZero();
        assertThat(finished.path("finishedAt").isNull()).isFalse();

        // bob is not a member: the project is concealed, and its tasks are indistinguishable from missing ones.
        bob.problem(bob.get("/api/v1/jobs/" + queued), 404, "PROJECT_NOT_FOUND");
        alice.problem(alice.get("/api/v1/jobs/" + jobId("trace-query-hidden")), 404, "PROJECT_NOT_FOUND");

        // A root scan belongs to no project, so only an administrator may read it.
        alice.problem(alice.get("/api/v1/jobs/" + jobId("trace-query-scan")), 403, "FORBIDDEN");
        JsonNode scan = admin.tree(admin.get("/api/v1/jobs/" + jobId("trace-query-scan")));
        assertThat(scan.path("projectId").isNull()).isTrue();
        assertThat(scan.path("rootId").asLong()).isEqualTo(rootId());
        assertThat(scan.path("status").asText()).isEqualTo("RUNNING");

        alice.problem(alice.get("/api/v1/jobs/999999"), 404, "JOB_NOT_FOUND");
        anonymous().problem(anonymous().get("/api/v1/jobs/" + queued), 401, "UNAUTHENTICATED");
    }

    @Test
    @Order(3)
    void invalidQueryParametersAreRefusedInsteadOfBeingCoerced() throws Exception {
        HttpBrowser alice = login("alice", USER_PASSWORD);

        alice.problem(alice.get("/api/v1/jobs?page=-1"), 400, "INVALID_REQUEST");
        alice.problem(alice.get("/api/v1/jobs?size=0"), 400, "INVALID_REQUEST");
        alice.problem(alice.get("/api/v1/jobs?size=101"), 400, "INVALID_REQUEST");
        alice.problem(alice.get("/api/v1/jobs?projectId=0"), 400, "INVALID_REQUEST");
        alice.problem(alice.get("/api/v1/jobs/0"), 400, "INVALID_REQUEST");
        alice.problem(alice.get("/api/v1/jobs?status=NOT_A_STATUS"), 400, "INVALID_PARAMETERS");
        alice.problem(alice.get("/api/v1/jobs?sort=bogus"), 400, "INVALID_PARAMETERS");
        alice.problem(alice.get("/api/v1/jobs?direction=sideways"), 400, "INVALID_PARAMETERS");
    }

    private void prepareFixture() throws Exception {
        HttpBrowser admin = admin();
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Query root', '/tmp/apphub-query-root', SHA2('/tmp/apphub-query-root', 256), ?)
                """, userId("admin"));
        insertProject("Query project", "query-project");
        insertProject("Hidden query project", "hidden-query-project");
        insertMember(sharedProject(), "alice", "VIEWER", List.of());

        insertJob(sharedProject(), "STOP", "QUEUED", "trace-query-queued");
        insertJob(sharedProject(), "STOP", "SUCCEEDED", "trace-query-succeeded");
        insertJob(null, "SCAN", "RUNNING", "trace-query-scan");
        insertJob(hiddenProject(), "STOP", "QUEUED", "trace-query-hidden");
    }

    private void insertJob(Long projectId, String type, String status, String traceId) {
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, type, status, payload, requested_by,
                    idempotency_scope, idempotency_key, request_hash, trace_id, created_at)
                VALUES (?, ?, ?, ?, '{}', ?, ?, ?, SHA2(?, 256), ?, CURRENT_TIMESTAMP(6))
                """, projectId, rootId(), type, status, userId("admin"),
                projectId == null ? "root:" + rootId() : "project:" + projectId,
                "query-job-" + traceId, type, traceId);
        if ("SUCCEEDED".equals(status)) {
            jdbc.update("""
                    UPDATE execution_jobs SET started_at = DATE_ADD(created_at, INTERVAL 1 SECOND),
                        finished_at = DATE_ADD(created_at, INTERVAL 2 SECOND), exit_code = 0
                    WHERE trace_id = ?
                    """, traceId);
        }
        if ("RUNNING".equals(status)) {
            jdbc.update("UPDATE execution_jobs SET started_at = created_at WHERE trace_id = ?", traceId);
        }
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

    private void insertProject(String name, String relativePath) {
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, ?, ?, SHA2(?, 256))
                """, rootId(), name, relativePath, relativePath);
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> values = new ArrayList<>();
        page.path("items").forEach(item -> values.add(item.path("id").asLong()));
        return values;
    }

    private long jobId(String traceId) {
        return jdbc.queryForObject("SELECT id FROM execution_jobs WHERE trace_id = ?", Long.class, traceId);
    }

    private long sharedProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Query project'", Long.class);
    }

    private long hiddenProject() {
        return jdbc.queryForObject("SELECT id FROM projects WHERE name = 'Hidden query project'", Long.class);
    }

    private long rootId() {
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Query root'", Long.class);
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
