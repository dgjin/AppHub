package dev.apphub.api.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Locale;

/**
 * AI explanation provider settings. The wire protocol defaults to {@code gemini}; {@code openai} selects
 * any OpenAI-compatible endpoint (a local ollama, vLLM or LM Studio), whose {@code base-url} already
 * includes the version segment (e.g. {@code http://127.0.0.1:11434/v1}) and whose key travels as a
 * bearer token, so a placeholder is fine for a server that ignores it. An unrecognized protocol fails
 * startup instead of silently guessing. The API key defaults to empty, which keeps every explanation
 * failing closed with 503 instead of pretending an answer exists; the key itself is only ever read
 * server-side and is never logged, returned or included in any evidence. Bounds (timeout, log bytes)
 * and both quota dimensions have conservative defaults so an unconfigured deployment stays safe.
 */
@ConfigurationProperties(prefix = "apphub.ai")
public record AiProperties(String protocol, String apiKey, String model, String baseUrl, Integer timeoutSeconds,
                           Integer maxLogBytes, Integer maxOutputChars, Quota userQuota, Quota projectQuota) {

    private static final List<String> PROTOCOLS = List.of("gemini", "openai");

    /** One fixed-window quota: at most maxRequests within windowSeconds. */
    public record Quota(Integer maxRequests, Integer windowSeconds) {
        public Quota {
            maxRequests = maxRequests == null || maxRequests < 1 ? 10 : maxRequests;
            windowSeconds = windowSeconds == null || windowSeconds < 1 ? 300 : windowSeconds;
        }
    }

    public AiProperties {
        protocol = protocol == null || protocol.isBlank() ? "gemini" : protocol.trim().toLowerCase(Locale.ROOT);
        if (!PROTOCOLS.contains(protocol)) {
            throw new IllegalArgumentException(
                    "apphub.ai.protocol must be one of " + PROTOCOLS + ", not '" + protocol + "'.");
        }
        apiKey = apiKey == null ? "" : apiKey.trim();
        model = model == null || model.isBlank() ? "gemini-2.5-flash" : model.trim();
        baseUrl = baseUrl == null || baseUrl.isBlank()
                ? "https://generativelanguage.googleapis.com"
                : stripTrailingSlashes(baseUrl.trim());
        timeoutSeconds = timeoutSeconds == null || timeoutSeconds < 1 ? 20
                : Math.min(timeoutSeconds, 120);
        maxLogBytes = maxLogBytes == null || maxLogBytes < 1 ? 8192 : Math.min(maxLogBytes, 65536);
        maxOutputChars = maxOutputChars == null || maxOutputChars < 1 ? 32_000
                : Math.min(maxOutputChars, 32_000);
        userQuota = userQuota == null ? new Quota(null, null) : userQuota;
        projectQuota = projectQuota == null ? new Quota(null, null) : projectQuota;
    }

    /** Resolved on use so an unconfigured deployment still boots and fails closed per request. */
    public boolean configured() {
        return !apiKey.isBlank();
    }

    /** Whether the configured endpoint speaks the OpenAI-compatible chat-completions protocol. */
    public boolean openAiCompatible() {
        return "openai".equals(protocol);
    }

    private static String stripTrailingSlashes(String value) {
        String result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
