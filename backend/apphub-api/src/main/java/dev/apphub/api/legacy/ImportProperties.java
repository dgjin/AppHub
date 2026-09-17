package dev.apphub.api.legacy;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Directory holding operator-staged import packages. An empty value refuses every preview and import, so an
 * unconfigured deployment cannot be asked to read a package from an arbitrary location.
 */
@ConfigurationProperties(prefix = "apphub.imports")
public record ImportProperties(String packageDirectory, Integer maxRecordsPerImport) {

    public ImportProperties {
        packageDirectory = packageDirectory == null ? "" : packageDirectory.trim();
        maxRecordsPerImport = maxRecordsPerImport == null || maxRecordsPerImport < 1 ? 5000 : maxRecordsPerImport;
    }
}
