package dev.apphub.api.project;

import dev.apphub.core.error.DomainException;

/** Parses the single strong entity tag used for optimistic preconditions on editable aggregates. */
final class EntityTags {
    private EntityTags() {
    }

    static long require(String ifMatch) {
        if (ifMatch != null && ifMatch.matches("\"(0|[1-9][0-9]{0,18})\"")) {
            try {
                return Long.parseLong(ifMatch.substring(1, ifMatch.length() - 1));
            } catch (NumberFormatException overflow) {
                // A syntactically valid 19-digit value can exceed a signed BIGINT.
            }
        }
        throw new DomainException(400, "INVALID_REQUEST",
                "If-Match must contain exactly one quoted nonnegative version.");
    }

    static String format(long version) {
        return "\"" + version + "\"";
    }
}
