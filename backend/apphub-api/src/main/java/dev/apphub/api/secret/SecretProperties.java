package dev.apphub.api.secret;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Secret store location and master key. Both default to empty, which keeps every secret operation failing
 * closed with 503 rather than silently storing plaintext or inventing a key.
 */
@ConfigurationProperties(prefix = "apphub.secrets")
public record SecretProperties(String directory, String masterKey) {

    public SecretProperties {
        directory = directory == null ? "" : directory.trim();
        masterKey = masterKey == null ? "" : masterKey.trim();
    }
}
