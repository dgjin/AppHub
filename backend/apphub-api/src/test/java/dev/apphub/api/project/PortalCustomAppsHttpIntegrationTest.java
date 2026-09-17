package dev.apphub.api.project;

import dev.apphub.apitest.HttpBrowser;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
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
 * Manual portal app registration over real HTTP and MySQL: ADMIN-only writes with strong
 * preconditions, shared reads, magic-checked icon uploads and contract-bounded listing.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PortalCustomAppsHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    /** A real 1x1 PNG: the decoder output must start with the PNG magic bytes. */
    private static final String PNG_BASE64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8"
            + "z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_custom_app_test")
            .withUsername("apphub_custom_app")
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
    void registrationIsAdminOnlyAndReplacementHonorsStrongPreconditions() throws Exception {
        ensureUser("alice", "USER");
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);

        // Anonymous accounts cannot read the shared list; ordinary accounts read but never register.
        HttpBrowser anon = anonymous();
        anon.problem(anon.get("/api/v1/portal/custom-apps"), 401, "UNAUTHENTICATED");
        HttpResponse<String> empty = alice.get("/api/v1/portal/custom-apps");
        assertThat(empty.statusCode()).as(empty.body()).isEqualTo(200);
        assertThat(alice.tree(empty).path("total").asLong()).isZero();
        Map<String, Object> valid = Map.of("name", " Release Console ", "description", "Deployment status board.",
                "url", "https://apps.example.com/release", "category", " Tools ", "iconType", "URL",
                "iconUrl", "https://cdn.example.com/release.png");
        alice.problem(alice.json("POST", "/api/v1/portal/custom-apps", valid, alice.csrf()), 403, "FORBIDDEN");
        admin.problem(admin.json("POST", "/api/v1/portal/custom-apps", valid, null), 403, "INVALID_CSRF");

        // Malformed and rule-breaking registrations, including embedded credentials.
        admin.problem(admin.json("POST", "/api/v1/portal/custom-apps", Map.of(), admin.csrf()),
                400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", "/api/v1/portal/custom-apps", Map.of("name", "Nope", "description", "d",
                "url", "ftp://files.example.com"), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", "/api/v1/portal/custom-apps", Map.of("name", "Nope", "description", "d",
                        "url", "https://user:secret@apps.example.com/"), admin.csrf()),
                400, "INVALID_REQUEST", "user:secret");
        admin.problem(admin.json("POST", "/api/v1/portal/custom-apps", Map.of("name", "Nope", "description", "d",
                "url", "https://apps.example.com/", "iconType", "UPLOAD"), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", "/api/v1/portal/custom-apps", Map.of("name", "Nope", "description", "d",
                "url", "https://apps.example.com/", "iconType", "URL"), admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("POST", "/api/v1/portal/custom-apps", Map.of("name", "Nope", "description", "d",
                        "url", "https://apps.example.com/", "iconUrl", "https://cdn.example.com/auto.png"),
                admin.csrf()), 400, "INVALID_REQUEST");

        HttpResponse<String> created = admin.json("POST", "/api/v1/portal/custom-apps", valid, admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode app = admin.tree(created);
        String id = app.path("id").asText();
        String path = "/api/v1/portal/custom-apps/" + id;
        assertThat(id).matches("[1-9][0-9]{0,18}");
        assertThat(created.headers().firstValue("Location").orElseThrow()).isEqualTo(path);
        assertThat(created.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"0\"");
        assertThat(app.path("name").asText()).isEqualTo("Release Console");
        assertThat(app.path("category").asText()).isEqualTo("Tools");
        assertThat(app.path("iconType").asText()).isEqualTo("URL");
        assertThat(app.path("iconUrl").asText()).isEqualTo("https://cdn.example.com/release.png");
        assertThat(app.path("version").asLong()).isZero();
        assertThat(app.path("createdBy").asText()).isEqualTo(Long.toString(adminId()));
        assertThat(app.path("createdAt").asText()).endsWith("Z");
        assertThat(app.path("updatedAt").asText()).endsWith("Z");
        assertThat(created.body()).doesNotContain("iconBytes");

        // The shared read works for every enabled account; unknown entries are 404.
        HttpResponse<String> read = alice.get(path);
        assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
        assertThat(read.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"0\"");
        alice.problem(alice.get("/api/v1/portal/custom-apps/999999"), 404, "CUSTOM_APP_NOT_FOUND");

        // Replacement: ADMIN only, header precondition first, body version second.
        Map<String, Object> replace = Map.of("name", "Release Console", "description", "Deployment status board.",
                "url", "https://apps.example.com/release", "category", "Ops", "version", 0);
        alice.problem(alice.json("PUT", path, replace, alice.csrf(), "\"0\""), 403, "FORBIDDEN");
        admin.problem(admin.json("PUT", path, replace, admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("PUT", path, Map.of("name", "Release Console", "description", "Deployment status "
                + "board.", "url", "https://apps.example.com/release", "version", 7), admin.csrf(), "\"7\""),
                412, "PRECONDITION_FAILED");
        admin.problem(admin.json("PUT", path, Map.of("name", "Release Console", "description", "Deployment status "
                + "board.", "url", "https://apps.example.com/release", "version", 5), admin.csrf(), "\"0\""),
                409, "CONFLICT");
        admin.problem(admin.json("PUT", path, Map.of("name", "Release Console", "description", "Deployment status "
                + "board.", "url", "https://apps.example.com/release"), admin.csrf(), "\"0\""),
                400, "INVALID_REQUEST");
        admin.problem(admin.json("PUT", path, Map.of("name", "Release Console", "description", "d", "url",
                "https://apps.example.com/release", "iconType", "UPLOAD", "version", 0), admin.csrf(), "\"0\""),
                400, "INVALID_REQUEST");
        admin.problem(admin.json("PUT", path, Map.of("name", "Release Console", "description", "d", "url",
                "https://apps.example.com/release", "iconType", "URL", "version", 0), admin.csrf(), "\"0\""),
                400, "INVALID_REQUEST");
        admin.problem(admin.json("PUT", path, Map.of("name", "Release Console", "description", "d", "url",
                        "https://apps.example.com/release", "iconType", "AUTO", "iconUrl",
                        "https://cdn.example.com/auto.png", "version", 0), admin.csrf(), "\"0\""),
                400, "INVALID_REQUEST");

        HttpResponse<String> updated = admin.json("PUT", path, replace, admin.csrf(), "\"0\"");
        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
        JsonNode replaced = admin.tree(updated);
        assertThat(replaced.path("category").asText()).isEqualTo("Ops");
        // Omitting iconType preserves the current icon; only an explicit AUTO/URL switch clears it.
        assertThat(replaced.path("iconType").asText()).isEqualTo("URL");
        assertThat(replaced.path("iconUrl").asText()).isEqualTo("https://cdn.example.com/release.png");
        assertThat(replaced.path("version").asLong()).isEqualTo(1);
        assertThat(updated.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"1\"");

        // Deletion is ADMIN-only, physical and precondition-guarded.
        alice.problem(alice.json("DELETE", path, null, alice.csrf(), "\"1\""), 403, "FORBIDDEN");
        admin.problem(admin.json("DELETE", path, null, admin.csrf()), 400, "INVALID_REQUEST");
        admin.problem(admin.json("DELETE", path, null, admin.csrf(), "\"9\""), 412, "PRECONDITION_FAILED");
        admin.problem(admin.json("DELETE", "/api/v1/portal/custom-apps/999999", null, admin.csrf(), "\"0\""),
                404, "CUSTOM_APP_NOT_FOUND");
        assertThat(admin.json("DELETE", path, null, admin.csrf(), "\"1\"").statusCode()).isEqualTo(204);
        alice.problem(alice.get(path), 404, "CUSTOM_APP_NOT_FOUND");

        // Every mutation is audited with a redacted summary and no project scope.
        List<String> actions = new ArrayList<>();
        for (JsonNode event : admin.tree(admin.get("/api/v1/audit-events?size=100")).path("items")) {
            actions.add(event.path("action").asText());
            if (event.path("action").asText().startsWith("PORTAL_CUSTOM_APP_")) {
                assertThat(event.path("targetType").asText()).isEqualTo("PORTAL_CUSTOM_APP");
                assertThat(event.path("projectId").isNull()).isTrue();
            }
        }
        assertThat(actions).contains("PORTAL_CUSTOM_APP_CREATE", "PORTAL_CUSTOM_APP_UPDATE",
                "PORTAL_CUSTOM_APP_DELETE");
    }

    @Test
    @Order(2)
    void iconUploadsAreMagicCheckedServedNoStoreAndClearedByExplicitSwitches() throws Exception {
        ensureUser("alice", "USER");
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);
        long id = createApp(admin, Map.of("name", "Icon Console", "description", "Icon fixture.", "url",
                "https://icons.example.com/", "iconType", "URL", "iconUrl", "https://cdn.example.com/old.png"));
        String path = "/api/v1/portal/custom-apps/" + id;
        byte[] png = pngBytes();

        // AUTO/URL entries expose no uploaded bytes at all.
        alice.problem(alice.get(path + "/icon"), 404, "ICON_NOT_FOUND");

        // Only the administrator may attach bytes, and only with a matching strong precondition.
        alice.problemBytes(alice.bytes("PUT", path + "/icon", "image/png", png, alice.csrf(), "\"0\""),
                403, "FORBIDDEN");
        admin.problemBytes(admin.bytes("PUT", path + "/icon", "image/png", png, admin.csrf(), null),
                400, "INVALID_REQUEST");
        admin.problemBytes(admin.bytes("PUT", path + "/icon", "image/png", png, admin.csrf(), "\"4\""),
                412, "PRECONDITION_FAILED");

        // The size ceiling is checked before the media type, both before any state change.
        admin.problemBytes(admin.bytes("PUT", path + "/icon", "image/png", oversizedPng(), admin.csrf(), "\"0\""),
                413, "PAYLOAD_TOO_LARGE");
        admin.problemBytes(admin.bytes("PUT", path + "/icon", "image/png",
                "not an image".getBytes(StandardCharsets.UTF_8), admin.csrf(), "\"0\""), 415, "UNSUPPORTED_MEDIA_TYPE");
        admin.problemBytes(admin.bytes("PUT", path + "/icon", "image/png", jpegBytes(), admin.csrf(), "\"0\""),
                415, "UNSUPPORTED_MEDIA_TYPE");
        // SVG and scriptable formats are refused outright; the consumes whitelist never contains them.
        admin.problemBytes(admin.bytes("PUT", path + "/icon", "image/svg+xml",
                        "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes(StandardCharsets.UTF_8),
                        admin.csrf(), "\"0\""),
                415, "UNSUPPORTED_MEDIA_TYPE");

        // A real PNG replaces the linked icon and advances the version.
        HttpResponse<byte[]> uploaded = admin.bytes("PUT", path + "/icon", "image/png", png, admin.csrf(), "\"0\"");
        assertThat(uploaded.statusCode()).as(new String(uploaded.body(), StandardCharsets.UTF_8)).isEqualTo(200);
        assertThat(uploaded.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"1\"");
        JsonNode stored = admin.treeBytes(uploaded);
        assertThat(stored.path("iconType").asText()).isEqualTo("UPLOAD");
        assertThat(stored.path("iconUrl").isNull()).isTrue();
        assertThat(stored.path("version").asLong()).isEqualTo(1);

        // Every enabled account reads the bytes back unchanged, uncached and unsniffable.
        HttpResponse<byte[]> icon = alice.bytes("GET", path + "/icon", null, null, null, null);
        assertThat(icon.statusCode()).isEqualTo(200);
        assertThat(icon.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("image/png");
        assertThat(icon.headers().firstValue("X-Content-Type-Options").orElseThrow()).isEqualTo("nosniff");
        assertThat(icon.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(icon.body()).isEqualTo(png);

        // JSON views never inline the bytes.
        HttpResponse<String> detail = alice.get(path);
        assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
        assertThat(detail.body()).doesNotContain("iconBytes", "iVBORw0KGgo");

        // Omitting iconType keeps the upload; an explicit AUTO clears it.
        HttpResponse<String> renamed = admin.json("PUT", path, Map.of("name", "Icon Console 2", "description",
                "Renamed only.", "url", "https://icons.example.com/", "version", 1), admin.csrf(), "\"1\"");
        assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
        JsonNode renamedApp = admin.tree(renamed);
        assertThat(renamedApp.path("iconType").asText()).isEqualTo("UPLOAD");
        assertThat(renamedApp.path("version").asLong()).isEqualTo(2);
        assertThat(alice.bytes("GET", path + "/icon", null, null, null, null).body()).isEqualTo(png);

        HttpResponse<String> cleared = admin.json("PUT", path, Map.of("name", "Icon Console 3", "description",
                "Cleared icon.", "url", "https://icons.example.com/", "iconType", "AUTO", "version", 2),
                admin.csrf(), "\"2\"");
        assertThat(cleared.statusCode()).as(cleared.body()).isEqualTo(200);
        assertThat(admin.tree(cleared).path("iconType").asText()).isEqualTo("AUTO");
        alice.problem(alice.get(path + "/icon"), 404, "ICON_NOT_FOUND");
    }

    @Test
    @Order(3)
    void listingIsNewestFirstFilterableAndContractBounded() throws Exception {
        ensureUser("alice", "USER");
        HttpBrowser admin = admin();
        HttpBrowser alice = login("alice", USER_PASSWORD);

        createApp(admin, Map.of("name", "Alpha App", "description", "First.", "url", "https://alpha.example.com/",
                "category", "Ops"));
        createApp(admin, Map.of("name", "Beta App", "description", "Second.", "url", "https://beta.example.com/",
                "category", "Tools"));
        createApp(admin, Map.of("name", "Gamma App", "description", "Third.", "url", "https://gamma.example.com/"));

        HttpResponse<String> page = alice.get("/api/v1/portal/custom-apps?size=100");
        assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
        JsonNode body = alice.tree(page);
        assertThat(body.path("page").asInt()).isZero();
        assertThat(body.path("size").asInt()).isEqualTo(100);
        List<String> names = names(body);
        assertThat(names.indexOf("Gamma App")).isLessThan(names.indexOf("Beta App"));
        assertThat(names.indexOf("Beta App")).isLessThan(names.indexOf("Alpha App"));
        JsonNode newest = body.path("items").get(0);
        assertThat(newest.path("category").asText()).isEmpty();
        assertThat(newest.path("iconType").asText()).isEqualTo("AUTO");
        assertThat(newest.path("iconUrl").isNull()).isTrue();

        JsonNode ops = alice.tree(alice.get("/api/v1/portal/custom-apps?category=Ops"));
        assertThat(names(ops)).contains("Alpha App");
        for (JsonNode item : ops.path("items")) {
            assertThat(item.path("category").asText()).isEqualTo("Ops");
        }

        alice.problem(alice.get("/api/v1/portal/custom-apps?page=-1"), 400, "INVALID_REQUEST");
        alice.problem(alice.get("/api/v1/portal/custom-apps?size=101"), 400, "INVALID_REQUEST");
        alice.problem(alice.get("/api/v1/portal/custom-apps?category="), 400, "INVALID_REQUEST");
        alice.problem(alice.get("/api/v1/portal/custom-apps?category=" + "x".repeat(65)), 400, "INVALID_REQUEST");
    }

    private static byte[] pngBytes() {
        return Base64.getDecoder().decode(PNG_BASE64);
    }

    /** A JPEG magic prefix; enough to prove the mismatch is detected, not enough to be a real photo. */
    private static byte[] jpegBytes() {
        byte[] jpeg = new byte[64];
        jpeg[0] = (byte) 0xFF;
        jpeg[1] = (byte) 0xD8;
        jpeg[2] = (byte) 0xFF;
        return jpeg;
    }

    /** One byte over the ceiling, still carrying the PNG magic so only the size can be the reason. */
    private static byte[] oversizedPng() {
        byte[] data = new byte[524289];
        System.arraycopy(pngBytes(), 0, data, 0, 8);
        return data;
    }

    private static List<String> names(JsonNode page) {
        List<String> names = new ArrayList<>();
        page.path("items").forEach(item -> names.add(item.path("name").asText()));
        return names;
    }

    private long createApp(HttpBrowser admin, Map<String, Object> body) throws Exception {
        HttpResponse<String> response = admin.json("POST", "/api/v1/portal/custom-apps", body, admin.csrf());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return Long.parseLong(admin.tree(response).path("id").asText());
    }

    private long adminId() {
        return userId("admin");
    }

    private long userId(String username) {
        return jdbc.queryForObject("SELECT id FROM app_users WHERE username = ?", Long.class, username);
    }

    private void ensureUser(String username, String role) throws Exception {
        Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM app_users WHERE username = ?",
                Integer.class, username);
        if (existing != null && existing > 0) {
            return;
        }
        HttpBrowser admin = admin();
        HttpResponse<String> created = admin.json("POST", "/api/v1/admin/users",
                Map.of("username", username, "password", USER_PASSWORD, "displayName", username, "globalRole", role),
                admin.csrf());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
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
