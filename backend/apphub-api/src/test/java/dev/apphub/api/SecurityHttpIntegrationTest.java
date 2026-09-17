package dev.apphub.api;

import dev.apphub.api.config.BootstrapAdmin;
import dev.apphub.core.identity.UserRepository;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apphub.bootstrap.admin-username=admin",
        "apphub.bootstrap.admin-password=Bootstrap-test-password-123!",
        "apphub.security.login-rate-limit.max-attempts=100"
})
@Import(dev.apphub.apitest.FailureProbeConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SecurityHttpIntegrationTest {
    private static final String ADMIN_PASSWORD = "Bootstrap-test-password-123!";
    private static final String USER_PASSWORD = "Ordinary-test-password-456!";
    private static final String SECRET_MARKER = "request-secret-must-not-escape";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_http_test")
            .withUsername("apphub_test")
            .withPassword("database-test-password");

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
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean UserRepository users;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean PasswordEncoder passwords;
    @Autowired BootstrapAdmin bootstrap;
    private final List<HttpClient> clients = new java.util.ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void closeHttpClients() {
        clients.forEach(HttpClient::close);
    }

    @Test
    @Order(1)
    void bootstrapCreatesOneHashedAdminAndNeverResetsAnExistingPassword() throws Exception {
        var admin = users.findByUsernameIgnoreCase("ADMIN").orElseThrow();
        assertThat(admin.getGlobalRole()).isEqualTo("ADMIN");
        assertThat(admin.isEnabled()).isTrue();
        assertThat(admin.getPasswordHash()).startsWith("$2a$12$");
        assertThat(passwords.matches(ADMIN_PASSWORD, admin.getPasswordHash())).isTrue();
        String originalHash = admin.getPasswordHash();
        bootstrap.initialize("different-admin", "a-different-valid-password");
        bootstrap.initialize("admin", "");
        assertThat(users.count()).isEqualTo(1);
        assertThat(users.findById(admin.getId()).orElseThrow().getPasswordHash()).isEqualTo(originalHash);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1", Integer.class))
                .isGreaterThanOrEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'USER_BOOTSTRAP'", Integer.class))
                .isEqualTo(1);

        Browser browser = browser();
        HttpResponse<String> health = browser.get("/actuator/health");
        assertThat(health.statusCode()).isEqualTo(200);
        JsonNode healthBody = json.readTree(health.body());
        assertThat(healthBody.size()).isEqualTo(2);
        assertThat(healthBody.path("groups").toString()).isEqualTo("[\"liveness\",\"readiness\"]");
        assertThat(healthBody.path("status").asText()).isEqualTo("UP");
        for (String path : List.of("/actuator/info", "/v3/api-docs", "/swagger-ui/index.html")) {
            problem(browser.get(path), 401, "UNAUTHENTICATED");
        }
        // Metrics are peer-restricted rather than role-restricted: this client reaches the API over
        // loopback, the default scrape peer, so the anonymous read succeeds and carries the apphub_* family.
        HttpResponse<String> metrics = browser.get("/actuator/prometheus");
        assertThat(metrics.statusCode()).isEqualTo(200);
        assertThat(metrics.body()).contains("apphub_jobs_queued", "apphub_observation_fresh");
    }

    @Test
    @Order(2)
    void anonymousAndInvalidCsrfRequestsFailWithoutEnumeratingUsers() throws Exception {
        Browser browser = browser();
        problem(browser.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
        problem(browser.get("/api/v1/admin/users"), 401, "UNAUTHENTICATED");
        problem(browser.login("admin", ADMIN_PASSWORD, null), 403, "INVALID_CSRF");
        Token token = browser.csrf();
        problem(browser.login("admin", ADMIN_PASSWORD, new Token("incorrect", token.headerName())), 403, "INVALID_CSRF");
        JsonNode wrongPassword = problem(browser.login("admin", USER_PASSWORD, token), 401, "INVALID_CREDENTIALS");
        JsonNode missingUser = problem(browser.login("does-not-exist", USER_PASSWORD, browser.csrf()), 401, "INVALID_CREDENTIALS");
        assertThat(wrongPassword.path("detail").asText()).isEqualTo(missingUser.path("detail").asText());
        problem(browser.send("POST", "/api/v1/auth/login", "application/json", "{}", browser.csrf()), 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    @Order(3)
    void loginRotatesJdbcSessionClearsCsrfAndLogoutInvalidatesIt() throws Exception {
        Browser browser = browser();
        Token before = browser.csrf();
        String anonymousCookie = browser.cookie();
        assertThat(anonymousCookie).isNotBlank();
        HttpResponse<String> login = browser.login("admin", ADMIN_PASSWORD, before);
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode summary = json.readTree(login.body());
        assertThat(summary.path("id").isString()).isTrue();
        assertThat(summary.path("username").asText()).isEqualTo("admin");
        assertThat(summary.size()).isEqualTo(4);
        noSecrets(login.body());
        String authenticatedCookie = browser.cookie();
        assertThat(authenticatedCookie).isNotEqualTo(anonymousCookie);
        assertThat(browser.get("/api/v1/auth/me").statusCode()).isEqualTo(200);
        problem(replayCookie(anonymousCookie), 401, "UNAUTHENTICATED");
        problem(browser.send("POST", "/api/v1/auth/logout", "application/json", "", before), 403, "INVALID_CSRF");
        assertThat(browser.get("/api/v1/auth/me").statusCode()).isEqualTo(200);

        String rawSessionId = new String(Base64.getDecoder().decode(authenticatedCookie), StandardCharsets.UTF_8);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE SESSION_ID = ?", Integer.class, rawSessionId))
                .isEqualTo(1);
        List<byte[]> attributes = jdbc.query("SELECT a.ATTRIBUTE_BYTES FROM SPRING_SESSION_ATTRIBUTES a JOIN SPRING_SESSION s ON s.PRIMARY_ID = a.SESSION_PRIMARY_ID WHERE s.SESSION_ID = ?",
                (row, number) -> row.getBytes(1), rawSessionId);
        assertThat(attributes).isNotEmpty();
        String stored = attributes.stream().map(bytes -> new String(bytes, StandardCharsets.ISO_8859_1))
                .reduce("", String::concat);
        assertThat(stored).contains("AppPrincipal").doesNotContain(ADMIN_PASSWORD, users.findByUsernameIgnoreCase("admin").orElseThrow().getPasswordHash());

        HttpResponse<String> logout = browser.send("POST", "/api/v1/auth/logout", "application/json", "", browser.csrf());
        assertThat(logout.statusCode()).isEqualTo(204);
        assertThat(logout.body()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE SESSION_ID = ?", Integer.class, rawSessionId))
                .isZero();
        problem(browser.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
        problem(replayCookie(authenticatedCookie), 401, "UNAUTHENTICATED");
    }

    @Test
    @Order(4)
    void lastEnabledAdministratorCannotBeDisabledOrDemoted() throws Exception {
        Browser admin = admin();
        String id = json.readTree(admin.get("/api/v1/auth/me").body()).path("id").asText();
        assertThat(users.countByGlobalRoleAndEnabledTrue("ADMIN")).isEqualTo(1);
        problem(update(admin, id, false, "ADMIN"), 409, "LAST_ADMIN");
        problem(update(admin, id, true, "USER"), 409, "LAST_ADMIN");
        var current = users.findById(Long.valueOf(id)).orElseThrow();
        assertThat(current.isEnabled()).isTrue();
        assertThat(current.getGlobalRole()).isEqualTo("ADMIN");
    }

    @Test
    @Order(5)
    void adminsCreateListAndUpdateUsersWithValidationAndUniqueNames() throws Exception {
        Browser admin = admin();
        String username = name();
        JsonNode created = create(admin, username, USER_PASSWORD, "USER");
        assertThat(created.path("id").isString()).isTrue();
        assertThat(created.path("enabled").asBoolean()).isTrue();
        String input = json.writeValueAsString(Map.of("username", username.toUpperCase(java.util.Locale.ROOT),
                "password", USER_PASSWORD, "displayName", "Other name", "globalRole", "USER"));
        problem(admin.send("POST", "/api/v1/admin/users", "application/json", input, admin.csrf()), 409, "USERNAME_EXISTS");
        problem(admin.send("POST", "/api/v1/admin/users", "application/json", input, null), 403, "INVALID_CSRF");
        assertThat(update(admin, created.path("id").asText(), false, "USER").statusCode()).isEqualTo(200);
        JsonNode page = json.readTree(admin.get("/api/v1/admin/users").body());
        assertThat(page.path("items").isArray()).isTrue();
        assertThat(page.path("page").asInt()).isZero();
        assertThat(page.path("size").asInt()).isEqualTo(20);
        assertThat(page.path("total").asLong()).isGreaterThanOrEqualTo(2);
        noSecrets(page.toString());
        problem(admin.get("/api/v1/admin/users?size=101"), 400, "INVALID_REQUEST");
        problem(admin.get("/api/v1/admin/users?page=-1"), 400, "INVALID_REQUEST");
        problem(admin.get("/api/v1/admin/users?sort=passwordHash"), 400, "INVALID_REQUEST");
        problem(update(admin, "9223372036854775807", true, "USER"), 404, "USER_NOT_FOUND");
        problem(update(admin, "not-an-id", true, "USER"), 400, "INVALID_REQUEST");
        problem(admin.send("PUT", "/api/v1/admin/users/" + created.path("id").asText(), "application/json", "{}", admin.csrf()),
                400, "INVALID_REQUEST");
    }

    @Test
    @Order(6)
    void ordinaryUsersCannotAccessAdminActuatorOrDocumentation() throws Exception {
        Browser admin = admin();
        String username = name();
        create(admin, username, USER_PASSWORD, "USER");
        Browser user = login(username, USER_PASSWORD);
        for (String path : List.of("/api/v1/admin/users", "/actuator/info", "/v3/api-docs", "/swagger-ui/index.html")) {
            problem(user.get(path), 403, "FORBIDDEN");
        }
        // Peer-restricted, not role-restricted: an ordinary session from a listed scrape peer reads metrics
        // without any role, while the public face never reaches actuator because nginx blocks it.
        assertThat(user.get("/actuator/prometheus").statusCode()).isEqualTo(200);
        problem(user.send("POST", "/api/v1/admin/users", "application/json", "{}", user.csrf()), 403, "FORBIDDEN");
        assertThat(admin.get("/actuator/info").statusCode()).isEqualTo(200);
        assertThat(admin.get("/actuator/prometheus").statusCode()).isEqualTo(200);
        assertThat(admin.get("/v3/api-docs").statusCode()).isEqualTo(200);
        assertThat(admin.get("/swagger-ui/index.html").statusCode()).isEqualTo(200);
        assertThat(admin.get("/actuator/env").statusCode()).isEqualTo(404);
    }

    @Test
    @Order(7)
    void disablingAccountRevokesAnExistingSessionAndHidesAccountStatusOnLogin() throws Exception {
        Browser admin = admin();
        String username = name();
        String id = create(admin, username, USER_PASSWORD, "USER").path("id").asText();
        Browser user = login(username, USER_PASSWORD);
        String oldCookie = user.cookie();
        assertThat(update(admin, id, false, "USER").statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME = ?", Integer.class, username)).isZero();
        Browser newSession = browser();
        problem(newSession.login(username, USER_PASSWORD, newSession.csrf()), 401, "INVALID_CREDENTIALS");
        assertThat(update(admin, id, true, "USER").statusCode()).isEqualTo(200);
        problem(user.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
        problem(replayCookie(oldCookie), 401, "UNAUTHENTICATED");
        assertThat(login(username, USER_PASSWORD).get("/api/v1/auth/me").statusCode()).isEqualTo(200);
    }

    @Test
    @Order(8)
    void roleChecksUseDatabaseRatherThanTheRoleAtLogin() throws Exception {
        Browser admin = admin();
        String username = name();
        String id = create(admin, username, USER_PASSWORD, "ADMIN").path("id").asText();
        Browser formerlyAdmin = login(username, USER_PASSWORD);
        assertThat(formerlyAdmin.get("/api/v1/admin/users").statusCode()).isEqualTo(200);
        String oldCookie = formerlyAdmin.cookie();
        assertThat(update(admin, id, true, "USER").statusCode()).isEqualTo(200);
        problem(formerlyAdmin.get("/api/v1/admin/users"), 401, "UNAUTHENTICATED");
        problem(replayCookie(oldCookie), 401, "UNAUTHENTICATED");
        Browser relogged = login(username, USER_PASSWORD);
        problem(relogged.get("/api/v1/admin/users"), 403, "FORBIDDEN");
        problem(relogged.get("/actuator/info"), 403, "FORBIDDEN");
        assertThat(json.readTree(relogged.get("/api/v1/auth/me").body()).path("globalRole").asText()).isEqualTo("USER");
    }

    @Test
    @Order(9)
    void concurrentDemotionsCannotRemoveBothAdministrators() throws Exception {
        Browser first = admin();
        String firstId = json.readTree(first.get("/api/v1/auth/me").body()).path("id").asText();
        String secondName = name();
        String secondId = create(first, secondName, USER_PASSWORD, "ADMIN").path("id").asText();
        Browser second = login(secondName, USER_PASSWORD);
        Token firstToken = first.csrf();
        Token secondToken = second.csrf();
        String firstVersion = versionHeader(first, firstId);
        String secondVersion = versionHeader(second, secondId);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = executor.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return first.send("PUT", "/api/v1/admin/users/" + firstId, "application/json", "{\"enabled\":true,\"globalRole\":\"USER\"}", firstToken, firstVersion);
            });
            var two = executor.submit(() -> {
                ready.countDown();
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return second.send("PUT", "/api/v1/admin/users/" + secondId, "application/json", "{\"enabled\":true,\"globalRole\":\"USER\"}", secondToken, secondVersion);
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(one.get(30, TimeUnit.SECONDS).statusCode(), two.get(30, TimeUnit.SECONDS).statusCode()))
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            if ("USER".equals(users.findById(Long.valueOf(firstId)).orElseThrow().getGlobalRole())) {
                assertThat(update(second, firstId, true, "ADMIN").statusCode()).isEqualTo(200);
            }
            assertThat(update(admin(), secondId, true, "USER").statusCode()).isEqualTo(200);
        }
        assertThat(users.countByGlobalRoleAndEnabledTrue("ADMIN")).isEqualTo(1);
    }

    @Test
    @Order(10)
    void passwordPolicyUsesUtf8BytesAndNeverAcceptsBcryptTruncation() throws Exception {
        Browser admin = admin();
        for (String password : List.of("short", "x".repeat(73), "界".repeat(25))) {
            String input = json.writeValueAsString(Map.of("username", name(), "password", password,
                    "displayName", "Invalid password", "globalRole", "USER"));
            problem(admin.send("POST", "/api/v1/admin/users", "application/json", input, admin.csrf()), 400, "INVALID_REQUEST");
        }
        String username = name();
        String password = "x".repeat(72);
        create(admin, username, password, "USER");
        Browser browser = browser();
        problem(browser.login(username, password + "x", browser.csrf()), 401, "INVALID_CREDENTIALS");
        assertThat(browser.login(username, password, browser.csrf()).statusCode()).isEqualTo(200);
        String unicodeName = name();
        create(admin, unicodeName, "界".repeat(24), "USER");
        assertThat(login(unicodeName, "界".repeat(24)).get("/api/v1/auth/me").statusCode()).isEqualTo(200);
    }

    @Test
    @Order(11)
    void errorsAreProblemDetailsAndNeverReturnSqlStackOrRequestSecrets() throws Exception {
        Browser admin = admin();
        problem(admin.send("POST", "/api/v1/admin/users", "application/json",
                "{\"password\":\"" + SECRET_MARKER + "\", broken-json", admin.csrf()), 400, "INVALID_REQUEST");
        problem(admin.get("/api/v1/test/failure"), 500, "INTERNAL_ERROR");
        for (String path : List.of("/api/v1/test/data-access-failure", "/api/v1/test/transaction-failure")) {
            JsonNode unavailable = problem(admin.get(path), 503, "SERVICE_UNAVAILABLE");
            assertThat(unavailable.path("detail").asText()).isEqualTo("The service is temporarily unavailable.");
        }
        problem(admin.get("/api/v1/not-found"), 404, "NOT_FOUND");
        String auditText = String.join("\n", jdbc.queryForList("SELECT COALESCE(details, '') FROM audit_events", String.class));
        noSecrets(auditText);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'USER_CREATE' AND trace_id IS NOT NULL", Integer.class)).isPositive();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'AUTH_LOGOUT'", Integer.class)).isPositive();
    }

    @Test
    @Order(12)
    void cookieHeadersTraceAndCorsDefaultsAreSafeAndBasicIsDisabled() throws Exception {
        Browser browser = browser();
        HttpResponse<String> csrf = browser.client.send(HttpRequest.newBuilder(uri("/api/v1/auth/csrf"))
                .header("X-Trace-Id", "attacker-controlled")
                .header("Origin", "https://untrusted.example")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(csrf.statusCode()).isEqualTo(200);
        String cookie = String.join(";", csrf.headers().allValues("set-cookie"));
        assertThat(cookie).contains("APPHUB_SESSION=", "HttpOnly", "SameSite=Lax").doesNotContain("JSESSIONID");
        assertThat(csrf.headers().firstValue("X-Trace-Id").orElseThrow()).isNotEqualTo("attacker-controlled");
        assertThat(csrf.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        assertThat(csrf.headers().firstValue("X-Content-Type-Options").orElseThrow()).isEqualTo("nosniff");
        assertThat(csrf.headers().firstValue("X-Frame-Options").orElseThrow()).isEqualTo("DENY");
        assertThat(csrf.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(csrf.headers().firstValue("Content-Security-Policy").orElseThrow()).contains("frame-ancestors 'none'");
        HttpResponse<String> basic = browser.client.send(HttpRequest.newBuilder(uri("/api/v1/auth/me"))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(("admin:" + ADMIN_PASSWORD).getBytes(StandardCharsets.UTF_8)))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        problem(basic, 401, "UNAUTHENTICATED");
        assertThat(basic.headers().firstValue("WWW-Authenticate")).isEmpty();
    }

    @Test
    @Order(13)
    void idleAndAbsoluteSessionExpiryRejectCookieReplay() throws Exception {
        Browser idle = admin();
        String idleCookie = idle.cookie();
        String idleId = new String(Base64.getDecoder().decode(idleCookie), StandardCharsets.UTF_8);
        long expiredAt = System.currentTimeMillis() - Duration.ofMinutes(31).toMillis();
        jdbc.update("UPDATE SPRING_SESSION SET LAST_ACCESS_TIME = ?, EXPIRY_TIME = ? WHERE SESSION_ID = ?",
                expiredAt, expiredAt + Duration.ofMinutes(30).toMillis(), idleId);
        problem(idle.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
        problem(replayCookie(idleCookie), 401, "UNAUTHENTICATED");

        Browser absolute = admin();
        String absoluteCookie = absolute.cookie();
        String absoluteId = new String(Base64.getDecoder().decode(absoluteCookie), StandardCharsets.UTF_8);
        try (var bytes = new java.io.ByteArrayOutputStream(); var output = new java.io.ObjectOutputStream(bytes)) {
            output.writeObject(System.currentTimeMillis() - Duration.ofHours(8).toMillis());
            output.flush();
            assertThat(jdbc.update("UPDATE SPRING_SESSION_ATTRIBUTES a JOIN SPRING_SESSION s ON s.PRIMARY_ID = a.SESSION_PRIMARY_ID SET a.ATTRIBUTE_BYTES = ? WHERE s.SESSION_ID = ? AND a.ATTRIBUTE_NAME = ?",
                    bytes.toByteArray(), absoluteId, dev.apphub.api.security.ActiveUserFilter.AUTHENTICATED_AT)).isEqualTo(1);
        }
        problem(absolute.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
        problem(replayCookie(absoluteCookie), 401, "UNAUTHENTICATED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE SESSION_ID = ?", Integer.class, absoluteId)).isZero();
    }

    @Test
    @Order(14)
    void failedReloginPermanentlyClearsPreviouslyAuthenticatedSession() throws Exception {
        Browser browser = admin();
        String oldCookie = browser.cookie();
        problem(browser.login("admin", USER_PASSWORD, browser.csrf()), 401, "INVALID_CREDENTIALS");
        problem(browser.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
        problem(replayCookie(oldCookie), 401, "UNAUTHENTICATED");
        assertThat(browser.login("admin", ADMIN_PASSWORD, browser.csrf()).statusCode()).isEqualTo(200);
        assertThat(browser.cookie()).isNotEqualTo(oldCookie);
    }

    @Test
    @Order(15)
    void lateSessionPersistenceAfterDisableAndReenableCannotReviveAuthentication() throws Exception {
        Browser admin = admin();
        String username = name();
        String id = create(admin, username, USER_PASSWORD, "USER").path("id").asText();
        Browser user = login(username, USER_PASSWORD);
        String cookie = user.cookie();
        String sessionId = new String(Base64.getDecoder().decode(cookie), StandardCharsets.UTF_8);
        Map<String, Object> session = jdbc.queryForMap("SELECT * FROM SPRING_SESSION WHERE SESSION_ID = ?", sessionId);
        var attributes = jdbc.queryForList("SELECT * FROM SPRING_SESSION_ATTRIBUTES WHERE SESSION_PRIMARY_ID = ?", session.get("PRIMARY_ID"));
        assertThat(update(admin, id, false, "USER").statusCode()).isEqualTo(200);
        assertThat(update(admin, id, true, "USER").statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE SESSION_ID = ?", Integer.class, sessionId)).isZero();
        // Persist the captured login state after revocation, reproducing the late session-save interleaving.
        jdbc.update("INSERT INTO SPRING_SESSION (PRIMARY_ID, SESSION_ID, CREATION_TIME, LAST_ACCESS_TIME, MAX_INACTIVE_INTERVAL, EXPIRY_TIME, PRINCIPAL_NAME) VALUES (?, ?, ?, ?, ?, ?, ?)",
                session.get("PRIMARY_ID"), sessionId, session.get("CREATION_TIME"), session.get("LAST_ACCESS_TIME"),
                session.get("MAX_INACTIVE_INTERVAL"), session.get("EXPIRY_TIME"), username);
        for (var attribute : attributes) {
            jdbc.update("INSERT INTO SPRING_SESSION_ATTRIBUTES (SESSION_PRIMARY_ID, ATTRIBUTE_NAME, ATTRIBUTE_BYTES) VALUES (?, ?, ?)",
                    session.get("PRIMARY_ID"), attribute.get("ATTRIBUTE_NAME"), attribute.get("ATTRIBUTE_BYTES"));
        }
        problem(replayCookie(cookie), 401, "UNAUTHENTICATED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE SESSION_ID = ?", Integer.class, sessionId)).isZero();
        assertThat(login(username, USER_PASSWORD).get("/api/v1/auth/me").statusCode()).isEqualTo(200);
    }

    @Test
    @Order(16)
    void auditWriteFailuresNeverPreserveLoginOrLogoutAuthentication() throws Exception {
        Browser badLogin = admin();
        Browser goodLogin = admin();
        Browser logout = admin();
        String badCookie = badLogin.cookie();
        String goodCookie = goodLogin.cookie();
        String logoutCookie = logout.cookie();
        Token badToken = badLogin.csrf();
        Token goodToken = goodLogin.csrf();
        Token logoutToken = logout.csrf();
        try (var fixture = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                var statement = fixture.createStatement()) {
            statement.execute("CREATE TRIGGER reject_test_audit BEFORE INSERT ON audit_events FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test audit unavailable'");
            try {
                problem(badLogin.login("admin", USER_PASSWORD, badToken), 503, "SERVICE_UNAVAILABLE");
                problem(goodLogin.login("admin", ADMIN_PASSWORD, goodToken), 503, "SERVICE_UNAVAILABLE");
                problem(logout.send("POST", "/api/v1/auth/logout", "application/json", "", logoutToken), 503, "SERVICE_UNAVAILABLE");
                for (Browser browser : List.of(badLogin, goodLogin, logout)) {
                    problem(browser.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
                }
                for (String oldCookie : List.of(badCookie, goodCookie, logoutCookie)) {
                    problem(replayCookie(oldCookie), 401, "UNAUTHENTICATED");
                }
            } finally {
                statement.execute("DROP TRIGGER reject_test_audit");
            }
        }
        assertThat(admin().get("/api/v1/auth/me").statusCode()).isEqualTo(200);
    }

    @Test
    @Order(17)
    void accountUpdatesRequireAnExactVersionAndNeverOverwriteStaleState() throws Exception {
        Browser admin = admin();
        JsonNode created = create(admin, name(), USER_PASSWORD, "USER");
        String id = created.path("id").asText();
        String path = "/api/v1/admin/users/" + id;
        String disable = "{\"enabled\":false,\"globalRole\":\"USER\"}";
        Token token = admin.csrf();
        String version = "\"" + created.path("version").asLong() + "\"";
        problem(admin.send("PUT", path, "application/json", disable, token), 400, "INVALID_REQUEST");
        for (String invalid : List.of("*", "0", "W/\"0\"", "\"-1\"", "\"00\"", "\"0\",\"1\"", "\"9223372036854775808\"")) {
            problem(admin.send("PUT", path, "application/json", disable, token, invalid), 400, "INVALID_REQUEST");
        }
        problem(admin.client.send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json").header(token.headerName(), token.token())
                .header("If-Match", version).header("If-Match", version)
                .PUT(HttpRequest.BodyPublishers.ofString(disable)).build(), HttpResponse.BodyHandlers.ofString()), 400, "INVALID_REQUEST");
        HttpResponse<String> changed = admin.send("PUT", path, "application/json", disable, token, version);
        assertThat(changed.statusCode()).isEqualTo(200);
        JsonNode current = json.readTree(changed.body());
        assertThat(current.path("version").asLong()).isEqualTo(created.path("version").asLong() + 1);
        assertThat(changed.headers().firstValue("ETag").orElseThrow()).isEqualTo("\"" + current.path("version").asLong() + "\"");
        Long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'USER_UPDATE' AND target_id = ?", Long.class, id);
        problem(admin.send("PUT", path, "application/json", "{\"enabled\":true,\"globalRole\":\"ADMIN\"}", token, version),
                412, "PRECONDITION_FAILED");
        var persisted = users.findById(Long.valueOf(id)).orElseThrow();
        assertThat(persisted.isEnabled()).isFalse();
        assertThat(persisted.getGlobalRole()).isEqualTo("USER");
        assertThat(persisted.getVersion()).isEqualTo(current.path("version").asLong());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'USER_UPDATE' AND target_id = ?", Long.class, id)).isEqualTo(audits);
    }

    @Test
    @Order(18)
    void generatedOpenApiDeclaresRequiredAccountVersionHeader() throws Exception {
        HttpResponse<String> response = admin().get("/v3/api-docs");
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode operation = json.readTree(response.body()).path("paths").path("/api/v1/admin/users/{userId}").path("put");
        assertThat(operation.isObject()).isTrue();
        boolean found = false;
        for (JsonNode parameter : operation.path("parameters")) {
            if ("header".equals(parameter.path("in").asText()) && "If-Match".equals(parameter.path("name").asText())) {
                assertThat(parameter.path("required").asBoolean()).isTrue();
                assertThat(parameter.path("schema").path("type").asText()).isEqualTo("string");
                found = true;
            }
        }
        assertThat(found).isTrue();
    }

    @Test
    @Order(19)
    void providerLookupFailureRevokesPreviousAuthenticationWithoutLeakingDetails() throws Exception {
        Browser browser = admin();
        String oldCookie = browser.cookie();
        Token token = browser.csrf();
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException(SECRET_MARKER))
                .when(users).findByUsernameIgnoreCase("admin");
        HttpResponse<String> failure;
        try {
            failure = browser.login("admin", ADMIN_PASSWORD, token);
        } finally {
            org.mockito.Mockito.reset(users);
        }
        problem(replayCookie(oldCookie), 401, "UNAUTHENTICATED");
        problem(browser.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
        problem(failure, 503, "SERVICE_UNAVAILABLE");
        assertThat(browser.login("admin", ADMIN_PASSWORD, browser.csrf()).statusCode()).isEqualTo(200);
    }

    @Test
    @Order(20)
    void providerPasswordMatchFailureRevokesPreviousAuthenticationWithoutLeakingDetails() throws Exception {
        Browser browser = admin();
        String oldCookie = browser.cookie();
        Token token = browser.csrf();
        HttpResponse<String> failure;
        try {
            org.mockito.Mockito.doThrow(new IllegalStateException(SECRET_MARKER))
                    .when(passwords).matches(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
            failure = browser.login("admin", ADMIN_PASSWORD, token);
        } finally {
            org.mockito.Mockito.reset(passwords);
        }
        problem(replayCookie(oldCookie), 401, "UNAUTHENTICATED");
        problem(browser.get("/api/v1/auth/me"), 401, "UNAUTHENTICATED");
        problem(failure, 503, "SERVICE_UNAVAILABLE");
        assertThat(browser.login("admin", ADMIN_PASSWORD, browser.csrf()).statusCode()).isEqualTo(200);
    }

    @Test
    @Order(1000)
    void excessiveLoginAttemptsAreRejectedWith429AndRetryAfter() throws Exception {
        Browser browser = browser();
        HttpResponse<String> response = null;
        // Invalid short passwords exercise the limiter without paying BCrypt cost 100 times.
        for (int attempt = 0; attempt <= 100; attempt++) {
            response = browser.login("admin", "invalid", browser.csrf());
            if (response.statusCode() == 429) {
                break;
            }
            assertThat(response.statusCode()).isEqualTo(401);
        }
        problem(response, 429, "LOGIN_RATE_LIMITED");
        assertThat(Long.parseLong(response.headers().firstValue("Retry-After").orElseThrow())).isPositive();
    }

    private Browser browser() { return new Browser(); }
    private Browser admin() throws Exception { return login("admin", ADMIN_PASSWORD); }
    private Browser login(String username, String password) throws Exception {
        Browser browser = browser();
        assertThat(browser.login(username, password, browser.csrf()).statusCode()).isEqualTo(200);
        return browser;
    }
    private URI uri(String path) { return URI.create("http://127.0.0.1:" + port + path); }
    private String name() { return "user-" + UUID.randomUUID().toString().substring(0, 12); }

    private JsonNode create(Browser browser, String username, String password, String role) throws Exception {
        String body = json.writeValueAsString(Map.of("username", username, "password", password,
                "displayName", "HTTP test user", "globalRole", role));
        HttpResponse<String> response = browser.send("POST", "/api/v1/admin/users", "application/json", body, browser.csrf());
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode result = json.readTree(response.body());
        assertThat(response.headers().firstValue("Location").orElseThrow()).endsWith("/" + result.path("id").asText());
        noSecrets(response.body());
        return result;
    }

    private HttpResponse<String> update(Browser browser, String id, boolean enabled, String role) throws Exception {
        return browser.send("PUT", "/api/v1/admin/users/" + id, "application/json",
                json.writeValueAsString(Map.of("enabled", enabled, "globalRole", role)), browser.csrf(), versionHeader(browser, id));
    }

    private String versionHeader(Browser browser, String id) throws Exception {
        HttpResponse<String> response = browser.get("/api/v1/admin/users?size=100");
        assertThat(response.statusCode()).isEqualTo(200);
        for (JsonNode user : json.readTree(response.body()).path("items")) {
            if (id.equals(user.path("id").asText())) {
                return "\"" + user.path("version").asLong() + "\"";
            }
        }
        return "\"0\"";
    }

    private HttpResponse<String> replayCookie(String cookie) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(uri("/api/v1/auth/me"))
                    .header("Cookie", "APPHUB_SESSION=" + cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private JsonNode problem(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response).isNotNull();
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/problem+json");
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(status);
        assertThat(body.path("code").asText()).isEqualTo(code);
        assertThat(body.path("type").asText()).isNotBlank();
        assertThat(body.path("title").asText()).isNotBlank();
        assertThat(body.path("detail").asText()).isNotBlank();
        assertThat(body.path("instance").asText()).startsWith("/");
        assertThat(body.path("traceId").asText()).isEqualTo(response.headers().firstValue("X-Trace-Id").orElseThrow());
        UUID.fromString(body.path("traceId").asText());
        noSecrets(response.body());
        return body;
    }

    private void noSecrets(String text) {
        assertThat(text).doesNotContain(ADMIN_PASSWORD, USER_PASSWORD, SECRET_MARKER, "passwordHash", "password_hash",
                "$2a$", "$2b$", "java.lang.", "SELECT ", "stackTrace", "database-test-password");
    }

    private record Token(String token, String headerName) { }

    private final class Browser {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies)
                .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

        private Browser() {
            clients.add(client);
        }

        private HttpResponse<String> get(String path) throws Exception {
            return send("GET", path, null, "", null);
        }
        private Token csrf() throws Exception {
            HttpResponse<String> response = get("/api/v1/auth/csrf");
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode body = json.readTree(response.body());
            return new Token(body.path("token").asText(), body.path("headerName").asText());
        }
        private String cookie() {
            return cookies.getCookieStore().getCookies().stream().filter(cookie -> "APPHUB_SESSION".equals(cookie.getName()))
                    .findFirst().orElseThrow().getValue();
        }
        private HttpResponse<String> login(String username, String password, Token token) throws Exception {
            String body = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                    + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
            return send("POST", "/api/v1/auth/login", "application/x-www-form-urlencoded", body, token);
        }
        private HttpResponse<String> send(String method, String path, String contentType, String body, Token token) throws Exception {
            return send(method, path, contentType, body, token, null);
        }
        private HttpResponse<String> send(String method, String path, String contentType, String body, Token token, String ifMatch) throws Exception {
            var request = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(30));
            if (ifMatch != null) {
                request.header("If-Match", ifMatch);
            }
            if (contentType != null) {
                request.header("Content-Type", contentType);
            }
            if (token != null) {
                request.header(token.headerName(), token.token());
            }
            request.method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

}
