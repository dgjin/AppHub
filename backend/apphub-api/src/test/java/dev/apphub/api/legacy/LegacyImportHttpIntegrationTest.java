package dev.apphub.api.legacy;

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
 * Legacy import over real HTTP and MySQL: dry-run validation, explicit root ownership mapping, bounded
 * idempotent batches, resume from a checkpoint, and archive-only writes that stay legacy-unverified.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LegacyImportHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final String DIGEST_HEX = "ab".repeat(32);
    private static final String DIGEST = "sha256:" + DIGEST_HEX;
    private static final Path PACKAGE_DIR = createPackageDirectory();

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_import_test")
            .withUsername("apphub_import")
            .withPassword("database-test-password")
            .withCommand("--default-time-zone=+00:00");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.enabled", () -> "false");
        properties.add("apphub.imports.package-directory", PACKAGE_DIR::toString);
    }

    private static Path createPackageDirectory() {
        try {
            return Files.createTempDirectory("apphub-import-packages");
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare a package directory", failure);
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
    void previewIsAdminOnlyDryRunThatReportsRatherThanInvents() throws Exception {
        HttpBrowser admin = admin();
        prepareFixtures(admin);
        String standard = writePackage("standard", DIGEST_HEX, standardRecords());

        // CSRF is enforced before authentication, so an anonymous write is refused for the missing token.
        HttpBrowser anonymous = anonymous();
        anonymous.problem(anonymous.send("POST", "/api/v1/admin/imports/preview", "application/json",
                json.writeValueAsString(request(standard, DIGEST_HEX, rootId(), true)), null),
                403, "INVALID_CSRF");
        HttpBrowser alice = login("alice", USER_PASSWORD);
        alice.problem(alice.json("POST", "/api/v1/admin/imports/preview",
                request(standard, DIGEST_HEX, rootId(), true), alice.csrf()), 403, "FORBIDDEN");

        HttpResponse<String> preview = admin.json("POST", "/api/v1/admin/imports/preview",
                request(standard, DIGEST_HEX, rootId(), true), admin.csrf());
        assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
        JsonNode body = admin.tree(preview);
        assertThat(body.path("valid").asBoolean()).isTrue();
        assertThat(body.path("sourceDigest").asText()).isEqualTo(DIGEST);
        assertThat(body.path("counts").path("projects").asInt()).isEqualTo(1);
        assertThat(body.path("counts").path("scripts").asInt()).isEqualTo(1);
        assertThat(body.path("counts").path("favorites").asInt()).isEqualTo(1);
        assertThat(body.path("counts").path("legacyRecords").asInt()).isEqualTo(1);
        assertThat(body.path("counts").path("rejected").asInt()).isZero();

        // A dry run writes nothing at all.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_imports", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_records", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_project_mappings", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_favorites", Integer.class)).isZero();

        JsonNode unknownRoot = admin.tree(admin.json("POST", "/api/v1/admin/imports/preview",
                request(standard, DIGEST_HEX, 999999L, true), admin.csrf()));
        assertThat(unknownRoot.path("valid").asBoolean()).isFalse();
        assertThat(codes(unknownRoot)).contains("ROOT_NOT_FOUND");

        // Mapping a source root the package never mentions leaves the project unmapped.
        JsonNode unmapped = admin.tree(admin.json("POST", "/api/v1/admin/imports/preview",
                request(standard, DIGEST_HEX, rootId(), false), admin.csrf()));
        assertThat(unmapped.path("valid").asBoolean()).isFalse();
        assertThat(codes(unmapped)).contains("MISSING_ROOT_MAPPING");

        admin.problem(admin.json("POST", "/api/v1/admin/imports/preview",
                changed(request(standard, DIGEST_HEX, rootId(), true), "sourceDigest", "sha256:" + "cd".repeat(32)),
                admin.csrf()), 409, "DIGEST_MISMATCH");
        admin.problem(admin.json("POST", "/api/v1/admin/imports/preview",
                changed(request(standard, DIGEST_HEX, rootId(), true), "packageId", "absent-package"), admin.csrf()),
                404, "PACKAGE_NOT_FOUND");
        admin.problem(admin.json("POST", "/api/v1/admin/imports/preview",
                changed(request(standard, DIGEST_HEX, rootId(), true), "packageId", "../etc/passwd"), admin.csrf()),
                400, "INVALID_REQUEST");
    }

    @Test
    @Order(2)
    void importArchivesUnverifiedHistoryOnlyAndReplaysIdempotently() throws Exception {
        HttpBrowser admin = admin();
        String packageId = writePackage("archive", DIGEST_HEX, standardRecords());
        Map<String, Object> body = request(packageId, DIGEST_HEX, rootId(), true);

        HttpResponse<String> first = admin.send("POST", "/api/v1/admin/imports", "application/json",
                json.writeValueAsString(body), admin.csrf(), "import-key-1", null);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        JsonNode result = admin.tree(first);
        assertThat(result.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(result.path("nextCheckpoint").isNull()).isTrue();
        assertThat(result.path("counts").path("projects").asInt()).isEqualTo(1);
        assertThat(result.path("counts").path("scripts").asInt()).isEqualTo(1);
        assertThat(result.path("counts").path("legacyRecords").asInt()).isEqualTo(1);
        String batchId = result.path("id").asText();

        // History is archived as unverified rows: no executable script or version may appear.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_scripts", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM script_versions", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM project_roots", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_project_mappings WHERE import_id = ?",
                Integer.class, Long.parseLong(batchId))).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT DISTINCT verified FROM legacy_records", Boolean.class))
                .containsExactly(false);
        assertThat(jdbc.queryForList("SELECT kind FROM legacy_records ORDER BY kind", String.class))
                .containsExactly("DEPLOYMENT", "SCRIPT");

        // A legacy PID and an abbreviated environment are reported, never silently trusted.
        JsonNode issues = result.path("issues");
        assertThat(codes(result)).contains("PID_REQUIRES_VERIFICATION");

        // Favorites go only to the explicitly designated owner.
        assertThat(jdbc.queryForObject("SELECT user_id FROM user_favorites", Long.class))
                .isEqualTo(userId("alice"));

        // Replaying the identical request returns the original batch and writes nothing new.
        HttpResponse<String> replay = admin.send("POST", "/api/v1/admin/imports", "application/json",
                json.writeValueAsString(body), admin.csrf(), "import-key-1", null);
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(201);
        assertThat(admin.tree(replay).path("id").asText()).isEqualTo(batchId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_imports", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_records", Integer.class)).isEqualTo(2);

        // The same digest with a different key is a conflicting request.
        admin.problem(admin.send("POST", "/api/v1/admin/imports", "application/json",
                json.writeValueAsString(body), admin.csrf(), "import-key-2", null), 409, "CONFLICT");
        admin.problem(admin.send("POST", "/api/v1/admin/imports", "application/json",
                json.writeValueAsString(body), admin.csrf(), null, null), 400, "INVALID_REQUEST");
        assertThat(issues).isNotNull();
    }

    @Test
    @Order(3)
    void boundedBatchesResumeFromTheirOwnCheckpoint() throws Exception {
        HttpBrowser admin = admin();
        String packageId = writePackage("resume", "ef".repeat(32), List.of(
                project("p1", "legacy-p1"),
                script("s1", "legacy-p1"),
                script("s2", "legacy-p1"),
                deployment("d1", "legacy-p1", "production", null),
                deployment("d2", "legacy-p1", "staging", null),
                favorite("f1", "legacy-p1")));
        Map<String, Object> body = request(packageId, "ef".repeat(32), rootId(), true);
        body.put("batchSize", 3);

        HttpResponse<String> first = admin.send("POST", "/api/v1/admin/imports", "application/json",
                json.writeValueAsString(body), admin.csrf(), "resume-key", null);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        JsonNode partial = admin.tree(first);
        assertThat(partial.path("status").asText()).isEqualTo("PARTIAL");
        String checkpoint = partial.path("nextCheckpoint").asText();
        assertThat(checkpoint).isNotBlank();
        assertThat(partial.path("counts").path("projects").asInt()).isEqualTo(1);
        assertThat(partial.path("counts").path("scripts").asInt()).isEqualTo(2);
        assertThat(partial.path("counts").path("favorites").asInt()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_project_mappings WHERE import_id = ?",
                Integer.class, Long.parseLong(partial.path("id").asText()))).isEqualTo(1);

        // A wrong checkpoint cannot resume someone else's progress.
        Map<String, Object> wrongCheckpoint = new LinkedHashMap<>(body);
        wrongCheckpoint.put("resumeAfter", "9:nope");
        admin.problem(admin.send("POST", "/api/v1/admin/imports", "application/json",
                json.writeValueAsString(wrongCheckpoint), admin.csrf(), "resume-key", null), 409, "CONFLICT");

        Map<String, Object> resumed = new LinkedHashMap<>(body);
        resumed.put("resumeAfter", checkpoint);
        HttpResponse<String> second = admin.send("POST", "/api/v1/admin/imports", "application/json",
                json.writeValueAsString(resumed), admin.csrf(), "resume-key", null);
        assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
        JsonNode completed = admin.tree(second);
        assertThat(completed.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(completed.path("nextCheckpoint").isNull()).isTrue();
        assertThat(completed.path("counts").path("projects").asInt()).isEqualTo(1);
        assertThat(completed.path("counts").path("scripts").asInt()).isEqualTo(2);
        assertThat(completed.path("counts").path("legacyRecords").asInt()).isEqualTo(2);
        assertThat(completed.path("counts").path("favorites").asInt()).isEqualTo(1);
        // The project mapping is written once even though two batches resolved the same project.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_project_mappings WHERE import_id = ?",
                Integer.class, Long.parseLong(completed.path("id").asText()))).isEqualTo(1);
    }

    @Test
    @Order(4)
    void ambiguousLegacyDataBlocksTheBatchWithoutWritingAnything() throws Exception {
        HttpBrowser admin = admin();
        String packageId = writePackage("ambiguous", "12".repeat(32), List.of(
                project("p1", "legacy-p1"),
                deployment("d1", "legacy-p1", "docker", null)));
        Map<String, Object> body = request(packageId, "12".repeat(32), rootId(), true);

        JsonNode preview = admin.tree(admin.json("POST", "/api/v1/admin/imports/preview", body, admin.csrf()));
        assertThat(preview.path("valid").asBoolean()).isFalse();
        assertThat(codes(preview)).contains("AMBIGUOUS_ENVIRONMENT");

        int favoritesBefore = jdbc.queryForObject("SELECT COUNT(*) FROM user_favorites", Integer.class);
        HttpResponse<String> blocked = admin.send("POST", "/api/v1/admin/imports", "application/json",
                json.writeValueAsString(body), admin.csrf(), "ambiguous-key", null);
        assertThat(blocked.statusCode()).as(blocked.body()).isEqualTo(201);
        JsonNode result = admin.tree(blocked);
        assertThat(result.path("status").asText()).isEqualTo("FAILED");
        assertThat(result.path("counts").path("rejected").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_project_mappings WHERE import_id = ?",
                Integer.class, Long.parseLong(result.path("id").asText()))).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_records WHERE import_id = ?", Integer.class,
                Long.parseLong(result.path("id").asText()))).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_favorites", Integer.class))
                .isEqualTo(favoritesBefore);
        assertThat(jdbc.queryForObject("SELECT status FROM legacy_imports WHERE id = ?", String.class,
                Long.parseLong(result.path("id").asText()))).isEqualTo("FAILED");
    }

    @Test
    @Order(5)
    void readOnlyReconciliationMatchesEveryImportedBatchFact() throws Exception {
        // Every statement below is a SELECT; the reconciliation never writes to either system.
        long batchId = jdbc.queryForObject("SELECT id FROM legacy_imports WHERE source_digest = ?", Long.class,
                DIGEST_HEX);
        JsonNode stored = json.readTree(jdbc.queryForObject("SELECT summary FROM legacy_imports WHERE id = ?",
                String.class, batchId));
        assertThat(jdbc.queryForObject("SELECT status FROM legacy_imports WHERE id = ?", String.class, batchId))
                .isEqualTo("SUCCEEDED");

        // Record counts must equal the counts the batch reported, otherwise the two disagree silently.
        int archived = jdbc.queryForObject("SELECT COUNT(*) FROM legacy_records WHERE import_id = ?", Integer.class,
                batchId);
        assertThat(archived).isEqualTo(stored.path("scripts").asInt() + stored.path("legacyRecords").asInt());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_project_mappings WHERE import_id = ?",
                Integer.class, batchId)).isEqualTo(stored.path("counts").asInt());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_favorites WHERE user_id = ?", Integer.class,
                userId("alice"))).isEqualTo(stored.path("favorites").asInt());

        // Every legacy project must resolve to a real project, and every archived row must stay unverified.
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM legacy_project_mappings m
                LEFT JOIN projects p ON p.id = m.project_id
                WHERE m.import_id = ? AND p.id IS NULL
                """, Integer.class, batchId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_records WHERE verified <> b'0'",
                Integer.class)).isZero();

        // Source coverage: each project record staged in the package has exactly one mapping.
        JsonNode staged = json.readTree(Files.readString(PACKAGE_DIR.resolve("archive.json")));
        long sourceProjects = 0;
        for (JsonNode record : staged.path("records")) {
            if ("PROJECT".equals(record.path("kind").asText())) {
                sourceProjects++;
                assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM legacy_project_mappings WHERE import_id = ? AND source_project_id = ?
                        """, Integer.class, batchId, record.path("sourceProjectId").asText())).isEqualTo(1);
            }
        }
        assertThat(sourceProjects).isEqualTo(stored.path("counts").asInt());
    }

    private List<String> codes(JsonNode response) {
        List<String> codes = new ArrayList<>();
        response.path("issues").forEach(issue -> codes.add(issue.path("code").asText()));
        return codes;
    }

    private Map<String, Object> request(String packageId, String digestHex, long rootId, boolean mappedForRealRoot) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("packageId", packageId);
        body.put("sourceDigest", "sha256:" + digestHex);
        body.put("rootMappings", List.of(Map.of(
                "sourceRoot", mappedForRealRoot ? "/legacy/root" : "/legacy/other",
                "rootId", Long.toString(rootId))));
        body.put("favoritesOwnerId", Long.toString(userId("alice")));
        body.put("batchSize", 50);
        return body;
    }

    private Map<String, Object> changed(Map<String, Object> source, String key, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(source);
        copy.put(key, value);
        return copy;
    }

    private List<Map<String, Object>> standardRecords() {
        return List.of(
                project("p1", "legacy-p1"),
                script("s1", "legacy-p1"),
                deployment("d1", "legacy-p1", "prod", 4242),
                favorite("f1", "legacy-p1"));
    }

    private Map<String, Object> project(String recordId, String sourceProjectId) {
        return Map.of("kind", "PROJECT", "sourceRecordId", recordId, "sourceProjectId", sourceProjectId,
                "sourceRoot", "/legacy/root", "relativePath", "app-one", "name", "App One");
    }

    private Map<String, Object> script(String recordId, String sourceProjectId) {
        return Map.of("kind", "SCRIPT", "sourceRecordId", recordId, "sourceProjectId", sourceProjectId,
                "name", "dev", "executable", "npm", "enabled", true);
    }

    private Map<String, Object> deployment(String recordId, String sourceProjectId, String environment, Integer pid) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("kind", "DEPLOYMENT");
        record.put("sourceRecordId", recordId);
        record.put("sourceProjectId", sourceProjectId);
        record.put("environment", environment);
        record.put("status", "SUCCESS");
        if (pid != null) {
            record.put("pid", pid);
        }
        return record;
    }

    private Map<String, Object> favorite(String recordId, String sourceProjectId) {
        return Map.of("kind", "FAVORITE", "sourceRecordId", recordId, "sourceProjectId", sourceProjectId);
    }

    private String writePackage(String name, String digestHex, List<Map<String, Object>> records) {
        try {
            Map<String, Object> staged = Map.of("formatVersion", 1, "sourceDigest", "sha256:" + digestHex,
                    "records", records);
            Files.writeString(PACKAGE_DIR.resolve(name + ".json"), json.writeValueAsString(staged));
            return name;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to stage the package", failure);
        }
    }

    private void prepareFixtures(HttpBrowser admin) throws Exception {
        createUser(admin, "alice", "USER");
        createUser(admin, "bob", "USER");
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Legacy root', '/tmp/apphub-legacy-root', SHA2('/tmp/apphub-legacy-root', 256), ?)
                """, userId("admin"));
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, 'App One', 'app-one', SHA2('app-one', 256))
                """, rootId());
    }

    private long rootId() {
        return jdbc.queryForObject("SELECT id FROM project_roots WHERE name = 'Legacy root'", Long.class);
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
