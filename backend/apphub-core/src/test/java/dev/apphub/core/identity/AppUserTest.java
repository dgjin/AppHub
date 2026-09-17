package dev.apphub.core.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class AppUserTest {
    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "USER"})
    void initializesIdentityDefaultsAndMicrosecondUtcTime(String role) {
        Instant before = Instant.now().truncatedTo(ChronoUnit.MICROS);
        AppUser user = new AppUser("Alice", "encoded-hash", "Alice", role);

        assertThat(user.getId()).isNull();
        assertThat(user.getUsername()).isEqualTo("Alice");
        assertThat(user.getPasswordHash()).isEqualTo("encoded-hash");
        assertThat(user.getDisplayName()).isEqualTo("Alice");
        assertThat(user.getGlobalRole()).isEqualTo(role);
        assertThat(user.isEnabled()).isTrue();
        assertThat(user.getVersion()).isZero();
        assertThat(user.getSessionVersion()).isZero();
        assertThat(user.getCreatedAt()).isBetween(before, Instant.now());
        assertThat(user.getCreatedAt().getNano() % 1000).isZero();
    }

    @Test
    void supportsAccountUpdatesWithoutChangingCreationTime() {
        AppUser user = new AppUser("Alice", "encoded-hash", "Alice", "USER");
        Instant createdAt = user.getCreatedAt();
        user.setEnabled(false);
        user.setGlobalRole("ADMIN");
        user.setDisplayName("Administrator");
        user.setPasswordHash("replacement-hash");

        assertThat(user.isEnabled()).isFalse();
        assertThat(user.getGlobalRole()).isEqualTo("ADMIN");
        assertThat(user.getDisplayName()).isEqualTo("Administrator");
        assertThat(user.getPasswordHash()).isEqualTo("replacement-hash");
        assertThat(user.getCreatedAt()).isEqualTo(createdAt);
        assertThat(user.getVersion()).isZero();
        assertThat(user.getSessionVersion()).isEqualTo(2);
    }

    @Test
    void revokesSessionsOnlyOnTransitionsToDisabledAndNeverResetsOnEnable() {
        AppUser user = new AppUser("Alice", "hash", "Alice", "USER");
        user.setEnabled(true);
        assertThat(user.getSessionVersion()).isZero();
        user.setEnabled(false);
        assertThat(user.getSessionVersion()).isEqualTo(1);
        user.setEnabled(false);
        assertThat(user.getSessionVersion()).isEqualTo(1);
        user.setEnabled(true);
        assertThat(user.getSessionVersion()).isEqualTo(1);
        user.setEnabled(false);
        assertThat(user.getSessionVersion()).isEqualTo(2);
    }

    @Test
    void revokesSessionsOnlyWhenAdministratorIsDemoted() {
        AppUser user = new AppUser("Alice", "hash", "Alice", "ADMIN");
        user.setGlobalRole("ADMIN");
        assertThat(user.getSessionVersion()).isZero();
        user.setGlobalRole("USER");
        assertThat(user.getSessionVersion()).isEqualTo(1);
        user.setGlobalRole("USER");
        assertThat(user.getSessionVersion()).isEqualTo(1);
        user.setGlobalRole("ADMIN");
        assertThat(user.getSessionVersion()).isEqualTo(1);
        user.setGlobalRole("USER");
        assertThat(user.getSessionVersion()).isEqualTo(2);
    }

    @Test
    void revokesSessionsOnlyWhenAnExistingPasswordHashChanges() {
        AppUser user = new AppUser("Alice", "hash", "Alice", "USER");
        user.setPasswordHash(new String("hash"));
        assertThat(user.getSessionVersion()).isZero();
        user.setPasswordHash("HASH");
        assertThat(user.getSessionVersion()).isEqualTo(1);
        user.setPasswordHash(new String("HASH"));
        assertThat(user.getSessionVersion()).isEqualTo(1);
        user.setPasswordHash("replacement-hash");
        assertThat(user.getSessionVersion()).isEqualTo(2);
    }

    @Test
    void displayNameChangesDoNotRevokeSessions() {
        AppUser user = new AppUser("Alice", "hash", "Alice", "USER");
        user.setDisplayName("New name");
        assertThat(user.getSessionVersion()).isZero();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"admin", "user", "ROOT", "ADMIN ", " USER"})
    void rejectsNonCanonicalRoles(String role) {
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AppUser("Alice", "encoded-hash", "Alice", role));
        AppUser user = new AppUser("Alice", "encoded-hash", "Alice", "ADMIN");
        assertThatIllegalArgumentException().isThrownBy(() -> user.setGlobalRole(role));
        assertThat(user.getGlobalRole()).isEqualTo("ADMIN");
        assertThat(user.getSessionVersion()).isZero();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void rejectsBlankAccountFieldsWithoutEchoingTheirValues(String value) {
        assertThatIllegalArgumentException().isThrownBy(() -> new AppUser(value, "hash", "Name", "USER"));
        assertThatIllegalArgumentException().isThrownBy(() -> new AppUser("name", value, "Name", "USER"));
        assertThatIllegalArgumentException().isThrownBy(() -> new AppUser("name", "hash", value, "USER"));
        AppUser user = new AppUser("name", "hash", "Name", "USER");
        assertThatIllegalArgumentException().isThrownBy(() -> user.setPasswordHash(value));
        assertThat(user.getPasswordHash()).isEqualTo("hash");
        assertThat(user.getSessionVersion()).isZero();
    }

    @Test
    void enforcesColumnLengthsAndLeavesValidValuesUntouched() {
        AppUser user = new AppUser("u".repeat(100), "h".repeat(255), "n".repeat(100), "USER");
        assertThat(user.getUsername()).hasSize(100);
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AppUser("u".repeat(101), "hash", "Name", "USER"));
        assertThatIllegalArgumentException().isThrownBy(() -> user.setDisplayName("n".repeat(101)));
        String secret = "sensitive-value".repeat(30);
        assertThatIllegalArgumentException().isThrownBy(() -> user.setPasswordHash(secret))
                .withMessageNotContaining(secret);
        assertThat(user.getPasswordHash()).isEqualTo("h".repeat(255));
        assertThat(user.getSessionVersion()).isZero();
    }

    @Test
    void neverSerializesThePasswordHashOrSessionVersion() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new SimpleModule()
                .addSerializer(Instant.class, ToStringSerializer.instance));
        String json = mapper.writeValueAsString(new AppUser("Alice", "private-encoded-hash", "Alice", "USER"));

        assertThat(json).contains("\"username\":\"Alice\"")
                .doesNotContain("passwordHash", "password_hash", "private-encoded-hash", "sessionVersion", "session_version");
    }
}
