package dev.apphub.api.project;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Operator-approved bases under which a root directory may be registered. An empty list denies every
 * registration, so an unconfigured deployment cannot widen the readable filesystem surface.
 *
 * <p>Registered through {@code @ConfigurationPropertiesScan} so the record's canonical constructor is
 * used for binding; a component-registered record would silently bind nothing and leave the list empty.
 */
@ConfigurationProperties(prefix = "apphub.roots")
public record RootProperties(List<String> allowedBases) {

    public RootProperties {
        allowedBases = allowedBases == null ? List.of() : List.copyOf(allowedBases);
    }
}
