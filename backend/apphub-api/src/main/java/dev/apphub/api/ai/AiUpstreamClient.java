package dev.apphub.api.ai;

import dev.apphub.core.error.DomainException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The only component that knows the provider API key: it is attached server-side to the outbound request
 * and is never logged, returned or embedded in any error text. Two wire protocols are spoken - the
 * official gemini one and any OpenAI-compatible chat-completions endpoint (a local ollama included) -
 * and the key goes wherever each protocol carries it. A bounded synchronous call maps a slow upstream
 * to 504 and an unreachable, rejecting or empty one to 503; fabricated advice is never produced
 * locally. The upstream response size is not trusted, so only the first text part is read.
 */
public final class AiUpstreamClient {
    private static final Logger LOG = LoggerFactory.getLogger(AiUpstreamClient.class);

    private final AiProperties properties;
    private final ObjectMapper json;
    private final HttpClient client;

    public AiUpstreamClient(AiProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** One bounded generation for an already derived, already bounded and redacted prompt. */
    public String generate(String prompt) {
        if (!properties.configured()) {
            throw new DomainException(503, "SERVICE_UNAVAILABLE", "No AI provider is configured.");
        }
        HttpRequest request;
        try {
            request = request(prompt);
        } catch (RuntimeException unusableRequest) {
            throw unavailable();
        }
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException timeout) {
            throw new DomainException(504, "UPSTREAM_TIMEOUT", "The AI provider did not answer in time.");
        } catch (IOException unreachable) {
            throw unavailable();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            // The upstream body may echo request content or credentials, so it is deliberately not surfaced.
            LOG.warn("AI upstream rejected the request: status={}", response.statusCode());
            throw unavailable();
        }
        return extractText(response.body());
    }

    /**
     * The request for the configured wire protocol. The gemini one carries the key in the query string
     * exactly like the official API; the OpenAI-compatible one carries it as a bearer token, which is
     * where anyone speaking that protocol (a local ollama included, even though it ignores the value)
     * expects it.
     */
    private HttpRequest request(String prompt) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .timeout(Duration.ofSeconds(properties.timeoutSeconds()))
                .header("Content-Type", "application/json");
        String url;
        HttpRequest.BodyPublisher body;
        if (properties.openAiCompatible()) {
            url = properties.baseUrl() + "/chat/completions";
            body = HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                    "model", properties.model(),
                    "messages", List.of(Map.of("role", "user", "content", prompt)))),
                    StandardCharsets.UTF_8);
            builder.header("Authorization", "Bearer " + properties.apiKey());
        } else {
            url = properties.baseUrl() + "/v1beta/models/" + properties.model()
                    + ":generateContent?key=" + URLEncoder.encode(properties.apiKey(), StandardCharsets.UTF_8);
            body = HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("contents",
                    List.of(Map.of("parts", List.of(Map.of("text", prompt)))))),
                    StandardCharsets.UTF_8);
        }
        return builder.uri(URI.create(url)).POST(body).build();
    }

    private String extractText(String body) {
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (RuntimeException malformed) {
            throw unavailable();
        }
        JsonNode text = properties.openAiCompatible()
                ? root.path("choices").path(0).path("message").path("content")
                : root.path("candidates").path(0).path("content").path("parts").path(0).path("text");
        if (!text.isTextual() || text.asText().isBlank()) {
            throw new DomainException(503, "SERVICE_UNAVAILABLE",
                    "The AI provider returned no usable explanation.");
        }
        return text.asText();
    }

    private static DomainException unavailable() {
        return new DomainException(503, "SERVICE_UNAVAILABLE", "The AI provider is unavailable.");
    }
}
