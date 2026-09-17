package dev.apphub.api.ai;

import com.sun.net.httpserver.HttpServer;
import dev.apphub.core.error.DomainException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The upstream client is the only place the provider key is used. These tests pin its observable behavior
 * against a local stub: the key travels in the request but never in errors, a slow upstream becomes 504,
 * a rejecting/empty/malformed one becomes 503, and an unconfigured key fails before any request is sent.
 * Both wire protocols are pinned: the gemini shape and the OpenAI chat-completions shape.
 */
class AiUpstreamClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static HttpServer stub;
    private static volatile String responseBody = candidate("来自测试上游的答复。");
    private static volatile int status = 200;
    private static volatile boolean alwaysSlow;

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                REQUESTS.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + "\n"
                        + (authorization == null ? "" : "Authorization: " + authorization + "\n") + body);
                if (alwaysSlow) {
                    Thread.sleep(2_500);
                }
                byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        stub.start();
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @AfterEach
    void reset() {
        REQUESTS.clear();
        responseBody = candidate("来自测试上游的答复。");
        status = 200;
        alwaysSlow = false;
    }

    @Test
    void anUnconfiguredKeyFailsClosedWithoutAnyRequest() {
        AiUpstreamClient client = client(properties("", 5, 2048));

        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> {
                    assertThat(((DomainException) error).getStatus()).isEqualTo(503);
                    assertThat(((DomainException) error).getCode()).isEqualTo("SERVICE_UNAVAILABLE");
                });
        assertThat(REQUESTS).isEmpty();
    }

    @Test
    void aSuccessfulCallCarriesTheKeyInTheUrlButNotInTheAnswer() {
        AiUpstreamClient client = client(properties("stub-secret-key", 5, 2048));

        String text = client.generate("context prompt");

        assertThat(text).isEqualTo("来自测试上游的答复。");
        assertThat(REQUESTS).hasSize(1);
        String request = REQUESTS.get(0);
        assertThat(request).startsWith("POST /v1beta/models/gemini-test:generateContent?key=stub-secret-key");
        assertThat(request).contains("context prompt");
    }

    @Test
    void aRejectingUpstreamBecomesServiceUnavailableWithSanitizedDetail() {
        status = 500;
        AiUpstreamClient client = client(properties("stub-secret-key", 5, 2048));

        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> {
                    DomainException domain = (DomainException) error;
                    assertThat(domain.getStatus()).isEqualTo(503);
                    assertThat(domain.getCode()).isEqualTo("SERVICE_UNAVAILABLE");
                    // The upstream body and the key are never surfaced.
                    assertThat(domain.getMessage()).doesNotContain("stub-secret-key");
                });
    }

    @Test
    void anEmptyOrMalformedUpstreamAnswerIsNeverFabricated() {
        AiUpstreamClient client = client(properties("stub-secret-key", 5, 2048));

        responseBody = "{\"candidates\":[]}";
        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> assertThat(((DomainException) error).getStatus()).isEqualTo(503));

        responseBody = "not json at all";
        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> assertThat(((DomainException) error).getStatus()).isEqualTo(503));

        responseBody = candidate("   ");
        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> assertThat(((DomainException) error).getStatus()).isEqualTo(503));
    }

    @Test
    void aSlowUpstreamIsATimeoutNotAnAnswer() {
        alwaysSlow = true;
        AiUpstreamClient client = client(properties("stub-secret-key", 1, 2048));

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> {
                    DomainException domain = (DomainException) error;
                    assertThat(domain.getStatus()).isEqualTo(504);
                    assertThat(domain.getCode()).isEqualTo("UPSTREAM_TIMEOUT");
                });
        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;
        assertThat(elapsedMillis).isLessThan(2_500);
    }

    @Test
    void anOpenAiCompatibleCallUsesTheChatCompletionsShape() {
        AiUpstreamClient client = client(properties("openai", "qwen-local", "placeholder-key", 5, 2048));
        responseBody = completion("来自本地模型的答复。");

        String text = client.generate("context prompt");

        assertThat(text).isEqualTo("来自本地模型的答复。");
        assertThat(REQUESTS).hasSize(1);
        String request = REQUESTS.get(0);
        // The key travels as a bearer token on this protocol, not in the URL, and the body is the
        // OpenAI chat-completions shape any compatible server (including a local ollama) accepts.
        assertThat(request).startsWith("POST /chat/completions");
        assertThat(request).contains("Authorization: Bearer placeholder-key");
        assertThat(request).contains("\"model\":\"qwen-local\"");
        assertThat(request).contains("\"role\":\"user\"");
        assertThat(request).contains("\"content\":\"context prompt\"");
    }

    @Test
    void anEmptyOrMalformedOpenAiAnswerIsNeverFabricated() {
        AiUpstreamClient client = client(properties("openai", "qwen-local", "placeholder-key", 5, 2048));

        responseBody = "{\"choices\":[]}";
        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> assertThat(((DomainException) error).getStatus()).isEqualTo(503));

        responseBody = "not json at all";
        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> assertThat(((DomainException) error).getStatus()).isEqualTo(503));

        responseBody = completion("   ");
        assertThatThrownBy(() -> client.generate("prompt"))
                .isInstanceOf(DomainException.class)
                .satisfies(error -> assertThat(((DomainException) error).getStatus()).isEqualTo(503));
    }

    @Test
    void anUnknownProtocolFailsInsteadOfBeingGuessed() {
        assertThatThrownBy(() -> new AiProperties("anthropic", "key", "model", "http://127.0.0.1", 5, 2048,
                null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("apphub.ai.protocol");
    }

    private static AiUpstreamClient client(AiProperties properties) {
        return new AiUpstreamClient(properties, JSON);
    }

    private static AiProperties properties(String apiKey, int timeoutSeconds, int maxLogBytes) {
        return properties("gemini", "gemini-test", apiKey, timeoutSeconds, maxLogBytes);
    }

    private static AiProperties properties(String protocol, String model, String apiKey, int timeoutSeconds,
            int maxLogBytes) {
        return new AiProperties(protocol, apiKey, model, "http://127.0.0.1:" + stub.getAddress().getPort(),
                timeoutSeconds, maxLogBytes, null, null, null);
    }

    private static String candidate(String text) {
        return JSON.writeValueAsString(Map.of("candidates",
                List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", text)))))));
    }

    private static String completion(String text) {
        return JSON.writeValueAsString(Map.of("choices",
                List.of(Map.of("message", Map.of("content", text), "finish_reason", "stop"))));
    }
}
