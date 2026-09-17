package dev.apphub.api.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which peers may read {@code /actuator/prometheus} without a session. This set is the whole boundary
 * between an anonymous metrics read and the admin-only actuator surface, so only literal addresses are
 * accepted: loopback by default, plus explicitly the address a containerised collector connects from.
 * Names, ranges and the wildcard addresses are rejected at startup instead of silently widening it.
 */
final class MetricsScrapePeers {
    private static final Pattern IPV4_SHAPE = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6_SHAPE = Pattern.compile("[0-9a-fA-F:]{2,45}");

    private final Set<String> peers;

    MetricsScrapePeers(List<String> configured) {
        Set<String> normalized = new HashSet<>();
        for (String entry : configured) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            normalized.add(literal(entry.trim()));
        }
        this.peers = Set.copyOf(normalized);
    }

    boolean permits(String remoteAddress) {
        if (remoteAddress == null || remoteAddress.isBlank()) {
            return false;
        }
        try {
            return peers.contains(literal(remoteAddress.trim()));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    /** Literal addresses only: a range or wildcard never qualifies, and a name is refused, not resolved. */
    private static String literal(String entry) {
        boolean ipv4 = IPV4_SHAPE.matcher(entry).matches();
        boolean ipv6 = entry.contains(":") && IPV6_SHAPE.matcher(entry).matches();
        if (!ipv4 && !ipv6) {
            throw new IllegalArgumentException("metrics scrape peers must be literal IP addresses: " + entry);
        }
        if (ipv4) {
            for (String octet : entry.split("\\.")) {
                if (Integer.parseInt(octet) > 255) {
                    throw new IllegalArgumentException("not an IPv4 address: " + entry);
                }
            }
        }
        InetAddress address;
        try {
            address = InetAddress.getByName(entry);
        } catch (UnknownHostException failure) {
            throw new IllegalArgumentException("not an IP address: " + entry, failure);
        }
        if (address.isAnyLocalAddress()) {
            // 0.0.0.0/:: would let every peer in and is never a real peer address.
            throw new IllegalArgumentException("the wildcard address is not a scrape peer: " + entry);
        }
        return address.getHostAddress();
    }
}
