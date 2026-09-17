package dev.apphub.api.project;

import dev.apphub.core.error.DomainException;

import java.net.URI;

/**
 * Shared validation for display links: absolute HTTP(S) only, no embedded credentials. A link is a
 * browser navigation target; the server never fetches, proxies or probes it.
 */
final class PortalLinks {
    private PortalLinks() {
    }

    /** Optional link: blank resolves to absent, anything else must be a valid absolute HTTP(S) URL. */
    static String optional(String value, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException invalid) {
            throw new DomainException(400, "INVALID_REQUEST", field + " must be a valid HTTP(S) URL.");
        }
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new DomainException(400, "INVALID_REQUEST",
                    field + " must be an absolute HTTP(S) URL without embedded credentials.");
        }
        return uri.toString();
    }

    /** Required link: a blank value is rejected instead of resolving to absent. */
    static String required(String value, String field) {
        String resolved = optional(value, field);
        if (resolved == null) {
            throw new DomainException(400, "INVALID_REQUEST", field + " is required.");
        }
        return resolved;
    }
}
