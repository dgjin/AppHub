package dev.apphub.api.config;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * The peer set is the whole boundary between an anonymous metrics read and the admin-only actuator
 * surface, so these cases pin both sides: a listed literal permits, every other peer denies, and a
 * configuration that would widen the surface fails at startup instead of being accepted quietly.
 */
class MetricsScrapePeersTest {
    @Test
    void listedLiteralAddressesPermitAndEverythingElseDenies() {
        MetricsScrapePeers peers = new MetricsScrapePeers(Arrays.asList("127.0.0.1", "::1", " ", null, "192.168.5.2"));

        assertThat(peers.permits("127.0.0.1")).isTrue();
        // The same loopback peer arrives in the long IPv6 form; normalisation must match it.
        assertThat(peers.permits("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(peers.permits("192.168.5.2")).isTrue();
        assertThat(peers.permits("10.0.0.7")).isFalse();
        assertThat(peers.permits("192.168.5.3")).isFalse();
        assertThat(peers.permits(null)).isFalse();
        assertThat(peers.permits("")).isFalse();
        assertThat(peers.permits("not-an-address")).isFalse();
    }

    @Test
    void aConfigurationThatWouldWidenTheSurfaceIsRejected() {
        // A name resolves to whatever the host's resolver says today: refuse it instead of guessing.
        assertThatIllegalArgumentException().isThrownBy(() -> new MetricsScrapePeers(List.of("collector.example")))
                .withMessageContaining("literal IP addresses");
        // A range covers peers that were never named.
        assertThatIllegalArgumentException().isThrownBy(() -> new MetricsScrapePeers(List.of("10.0.0.0/8")))
                .withMessageContaining("literal IP addresses");
        // The wildcard would permit every remote peer.
        assertThatIllegalArgumentException().isThrownBy(() -> new MetricsScrapePeers(List.of("0.0.0.0")))
                .withMessageContaining("wildcard");
        assertThatIllegalArgumentException().isThrownBy(() -> new MetricsScrapePeers(List.of("::")))
                .withMessageContaining("wildcard");
        // An octet outside 0-255 is not an address.
        assertThatIllegalArgumentException().isThrownBy(() -> new MetricsScrapePeers(List.of("999.1.1.1")))
                .withMessageContaining("not an IPv4 address");
    }
}
