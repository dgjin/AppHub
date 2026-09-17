package dev.apphub.api;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Starts only isolated, random-port test applications against this disposable MySQL database. */
@Testcontainers
class BootstrapStartupIntegrationTest {
    private static final String PASSWORD = "Startup-integration-password-123!";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_bootstrap_test")
            .withUsername("bootstrap_test")
            .withPassword("bootstrap-database-password");

    @Test
    void missingPasswordFailsStartupAndProductionCookieIsSecureThenRestartKeepsPassword() throws Exception {
        org.flywaydb.core.Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()).load().migrate();
        assertThatThrownBy(() -> {
            try (var unexpected = start("", "default")) {
                throw new AssertionError("An empty database must not start without a bootstrap password.");
            }
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APPHUB_BOOTSTRAP_ADMIN_PASSWORD is required");

        try (var first = start(PASSWORD, "production"); HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(uri(first, "/api/v1/auth/csrf"))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(String.join(";", response.headers().allValues("Set-Cookie")))
                    .contains("APPHUB_SESSION=", "Secure", "HttpOnly", "SameSite=Lax");
        }

        try (var restarted = start("", "default");
             HttpClient client = HttpClient.newBuilder()
                     .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build()) {
            ObjectMapper json = restarted.getBean(ObjectMapper.class);
            var csrf = client.send(HttpRequest.newBuilder(uri(restarted, "/api/v1/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            var token = json.readTree(csrf.body());
            var login = client.send(HttpRequest.newBuilder(uri(restarted, "/api/v1/auth/login"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header(token.path("headerName").asText(), token.path("token").asText())
                    .POST(HttpRequest.BodyPublishers.ofString("username=admin&password="
                            + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8))).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(login.statusCode()).isEqualTo(200);
            assertThat(json.readTree(login.body()).path("globalRole").asText()).isEqualTo("ADMIN");
            assertThat(login.body()).doesNotContain(PASSWORD, "passwordHash", "password_hash");
        }
    }

    private ConfigurableApplicationContext start(String bootstrapPassword, String profile) {
        return new SpringApplicationBuilder(AppHubApiApplication.class).registerShutdownHook(false).run(
                "--server.address=127.0.0.1", "--server.port=0", "--spring.profiles.active=" + profile,
                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                "--spring.datasource.username=" + MYSQL.getUsername(),
                "--spring.datasource.password=" + MYSQL.getPassword(),
                "--spring.flyway.enabled=false",
                "--apphub.bootstrap.admin-username=admin",
                "--apphub.bootstrap.admin-password=" + bootstrapPassword);
    }

    private URI uri(ConfigurableApplicationContext context, String path) {
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
