package dev.apphub.core.identity;

import dev.apphub.core.audit.AuditEvent;
import dev.apphub.core.audit.AuditRepository;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.error.DomainException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Always runs against a new MySQL container; unavailable Docker must fail, never skip. */
@Testcontainers
@SpringBootTest(classes = IdentityAndAuditMySqlTest.PersistenceConfiguration.class, properties = {
        "spring.main.web-application-type=none",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.jdbc.time_zone=UTC",
        "spring.sql.init.mode=never",
        "spring.session.jdbc.initialize-schema=never"
})
class IdentityAndAuditMySqlTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_core_test")
            .withUsername("apphub_test")
            .withPassword("isolated-test-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.user", () -> "root");
        properties.add("spring.flyway.password", MYSQL::getPassword);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {AppUser.class, AuditEvent.class})
    @EnableJpaRepositories(basePackageClasses = {UserRepository.class, AuditRepository.class})
    @Import(AuditService.class)
    static class PersistenceConfiguration {
    }

    @Autowired UserRepository users;
    @Autowired AuditRepository audits;
    @Autowired AuditService auditService;
    @Autowired JdbcTemplate jdbc;
    @Autowired Flyway flyway;
    @Autowired PlatformTransactionManager transactionManager;

    @BeforeEach
    void clearOnlyThisContainersTestData() {
        jdbc.update("DELETE FROM audit_events");
        jdbc.update("DELETE FROM projects");
        jdbc.update("DELETE FROM project_roots");
        jdbc.update("DELETE FROM app_users");
        jdbc.update("DELETE FROM SPRING_SESSION_ATTRIBUTES");
        jdbc.update("DELETE FROM SPRING_SESSION");
    }

    @Test
    void flywayCreatesTheSchemaThatHibernateValidatesAndCanBeRunAgain() {
        assertThat(flyway.info().applied()).hasSize(6);
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForList("""
                SELECT TABLE_NAME FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history'
                """, String.class)).contains(
                "app_users", "audit_events", "SPRING_SESSION", "SPRING_SESSION_ATTRIBUTES");
        assertThat(jdbc.queryForList("""
                SELECT ENGINE FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history'
                """, String.class)).containsOnly("InnoDB");
        assertThat(jdbc.queryForList("""
                SELECT TABLE_COLLATION FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history'
                """, String.class)).allMatch(collation -> collation.startsWith("utf8mb4_"));
        assertThat(jdbc.queryForList("""
                SELECT DATETIME_PRECISION FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND COLUMN_NAME = 'created_at'
                """, Integer.class)).isNotEmpty().containsOnly(6);
        assertThat(jdbc.queryForMap("""
                SELECT DATA_TYPE, IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'app_users' AND COLUMN_NAME = 'session_version'
                """)).containsEntry("DATA_TYPE", "bigint")
                .containsEntry("IS_NULLABLE", "NO")
                .containsEntry("COLUMN_DEFAULT", "0");
        assertThat(jdbc.queryForList("""
                SELECT DISTINCT INDEX_NAME FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'audit_events'
                """, String.class)).contains("ix_audit_events_project_created", "ix_audit_events_actor_created",
                "ix_audit_events_trace");
    }

    @Test
    void persistsDefaultsAndUtcMicrosecondsAndLooksUpUserIgnoringCase() {
        AppUser original = new AppUser("Alice", "case-Sensitive-HASH", "管理员", "ADMIN");
        AppUser saved = users.saveAndFlush(original);
        AppUser loaded = users.findByUsernameIgnoreCase("aLiCe").orElseThrow();

        assertThat(saved.getId()).isPositive();
        assertThat(loaded.getId()).isEqualTo(saved.getId());
        assertThat(loaded.getCreatedAt()).isEqualTo(original.getCreatedAt());
        assertThat(loaded.getPasswordHash()).isEqualTo("case-Sensitive-HASH");
        assertThat(loaded.getDisplayName()).isEqualTo("管理员");
        assertThat(loaded.isEnabled()).isTrue();
        assertThat(loaded.getVersion()).isZero();
        assertThat(loaded.getSessionVersion()).isZero();
        assertThat(users.countByGlobalRoleAndEnabledTrue("ADMIN")).isEqualTo(1);
        loaded.setEnabled(false);
        users.saveAndFlush(loaded);
        assertThat(users.countByGlobalRoleAndEnabledTrue("ADMIN")).isZero();
        assertThat(users.findById(saved.getId()).orElseThrow().getSessionVersion()).isEqualTo(1);
    }

    @Test
    void persistsSessionRevocationVersionAcrossReenableDemotionAndPasswordChanges() {
        AppUser user = users.saveAndFlush(new AppUser("Alice", "hash", "Alice", "ADMIN"));
        Long id = user.getId();
        user.setEnabled(false);
        users.saveAndFlush(user);
        user = users.findById(id).orElseThrow();
        assertThat(user.getSessionVersion()).isEqualTo(1);

        user.setEnabled(true);
        users.saveAndFlush(user);
        user = users.findById(id).orElseThrow();
        assertThat(user.isEnabled()).isTrue();
        assertThat(user.getSessionVersion()).isEqualTo(1);

        user.setGlobalRole("USER");
        users.saveAndFlush(user);
        user = users.findById(id).orElseThrow();
        assertThat(user.getSessionVersion()).isEqualTo(2);

        user.setPasswordHash("replacement-hash");
        users.saveAndFlush(user);
        user = users.findById(id).orElseThrow();
        assertThat(user.getSessionVersion()).isEqualTo(3);

        user.setDisplayName("New name");
        users.saveAndFlush(user);
        user = users.findById(id).orElseThrow();
        assertThat(user.getSessionVersion()).isEqualTo(3);
        assertThat(user.getVersion()).isEqualTo(5L);
        assertThat(jdbc.queryForObject("SELECT session_version FROM app_users WHERE id = ?", Long.class, id))
                .isEqualTo(3L);
    }

    @Test
    void databaseDefaultsSessionVersionToZeroAndRejectsNegativeOrNullValues() {
        insertUser("Alice", "USER");
        assertThat(jdbc.queryForObject("SELECT session_version FROM app_users WHERE username = 'Alice'", Long.class))
                .isZero();
        assertThatThrownBy(() -> jdbc.update("UPDATE app_users SET session_version = -1 WHERE username = 'Alice'"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .rootCause().isInstanceOfSatisfying(java.sql.SQLException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(3819));
        assertThatThrownBy(() -> jdbc.update("UPDATE app_users SET session_version = NULL WHERE username = 'Alice'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void databaseRejectsCaseInsensitiveDuplicateUsernameAndNonCanonicalRoles() {
        users.saveAndFlush(new AppUser("Alice", "hash", "Alice", "USER"));
        assertThatThrownBy(() -> users.saveAndFlush(new AppUser("aLiCe", "hash", "Other", "USER")))
                .isInstanceOf(DataIntegrityViolationException.class);
        for (String role : List.of("ROOT", "admin", "user", "ADMIN ")) {
            assertThatThrownBy(() -> insertUser("role-test", role))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class)
                    .rootCause().isInstanceOfSatisfying(java.sql.SQLException.class,
                            failure -> assertThat(failure.getErrorCode()).isEqualTo(3819));
        }
        assertThatThrownBy(() -> insertUser(null, "USER"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertUser("u".repeat(101), "USER"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void optimisticVersionPreventsLostAccountUpdates() {
        Long id = users.saveAndFlush(new AppUser("Alice", "hash", "Alice", "USER")).getId();
        AppUser first = users.findById(id).orElseThrow();
        AppUser stale = users.findById(id).orElseThrow();
        first.setDisplayName("First update");
        AppUser updated = users.saveAndFlush(first);
        assertThat(updated.getVersion()).isEqualTo(1L);
        stale.setEnabled(false);

        assertThatThrownBy(() -> users.saveAndFlush(stale)).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(users.findById(id).orElseThrow().isEnabled()).isTrue();
        assertThat(users.findById(id).orElseThrow().getDisplayName()).isEqualTo("First update");
    }

    @Test
    void auditAllowsAnonymousActorsButRequiresExistingProjectsAndPreservesHistory() {
        AppUser actor = users.saveAndFlush(new AppUser("admin", "hash", "Admin", "ADMIN"));
        jdbc.update("""
                INSERT INTO project_roots (name, canonical_path, path_hash, created_by)
                VALUES ('Test root', '/isolated-test-root', SHA2('/isolated-test-root', 256), ?)
                """, actor.getId());
        long rootId = jdbc.queryForObject("SELECT id FROM project_roots", Long.class);
        jdbc.update("""
                INSERT INTO projects (root_id, name, relative_path, path_hash)
                VALUES (?, 'Test project', 'project', SHA2('project', 256))
                """, rootId);
        long projectId = jdbc.queryForObject("SELECT id FROM projects", Long.class);
        auditService.record(actor.getId(), projectId, "USER_UPDATE", "USER", actor.getId().toString(),
                "SUCCESS", "d".repeat(4096), "trace-authenticated");
        auditService.record(null, null, "AUTH_LOGIN", "USER", null, "FAILURE", null, "trace-anonymous");
        AuditEvent stored = audits.findAll().stream().filter(e -> e.getActorId() != null).findFirst().orElseThrow();
        assertThat(stored.getActorId()).isEqualTo(actor.getId());
        assertThat(stored.getProjectId()).isEqualTo(projectId);
        assertThat(stored.getDetails()).hasSize(4096);
        assertThat(stored.getCreatedAt().getNano() % 1000).isZero();
        assertThat(jdbc.queryForObject("SELECT created_at FROM audit_events WHERE id = ?", Timestamp.class,
                stored.getId()).toInstant()).isEqualTo(stored.getCreatedAt());
        assertThatThrownBy(() -> jdbc.update("DELETE FROM app_users WHERE id = ?", actor.getId()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM projects WHERE id = ?", projectId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> auditService.record(actor.getId(), Long.MAX_VALUE, "TEST", "PROJECT", null,
                "FAILURE", null, "trace-missing-project"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(audits.count()).isEqualTo(2);
        assertThat(users.existsById(actor.getId())).isTrue();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO audit_events (actor_id, action, target_type, outcome, created_at)
                VALUES (?, 'TEST', 'USER', 'SUCCESS', CURRENT_TIMESTAMP(6))
                """, Long.MAX_VALUE)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO audit_events (action, target_type, outcome, details, created_at)
                VALUES ('TEST', 'USER', 'SUCCESS', ?, CURRENT_TIMESTAMP(6))
                """, "d".repeat(4097))).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void successfulMutationAndAuditShareTheSameTransaction() {
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            AppUser actor = users.saveAndFlush(new AppUser("rolled-back", "hash", "Name", "USER"));
            auditService.record(actor.getId(), null, "USER_CREATE", "USER", actor.getId().toString(),
                    "SUCCESS", null, "rolled-back-trace");
            throw new DomainException(409, "CONFLICT", "Operation rejected");
        })).isInstanceOf(DomainException.class);
        assertThat(users.count()).isZero();
        assertThat(audits.count()).isZero();
    }

    @Test
    void administratorLockSerializesConcurrentDemotions() throws Exception {
        users.saveAndFlush(new AppUser("first", "hash", "First", "ADMIN"));
        users.saveAndFlush(new AppUser("second", "hash", "Second", "ADMIN"));
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondAttempted = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            try {
                var first = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                    List<AppUser> administrators = users.findEnabledAdministratorsForUpdate();
                    assertThat(administrators).hasSize(2);
                    firstLocked.countDown();
                    await(releaseFirst);
                    administrators.getFirst().setGlobalRole("USER");
                    return administrators.getFirst().getId();
                }));
                assertThat(firstLocked.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                    secondAttempted.countDown();
                    List<AppUser> administrators = users.findEnabledAdministratorsForUpdate();
                    if (administrators.size() > 1) {
                        administrators.getLast().setEnabled(false);
                    }
                    return administrators.size();
                }));
                assertThat(secondAttempted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> second.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                releaseFirst.countDown();
                assertThat(first.get(10, TimeUnit.SECONDS)).isPositive();
                assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(1);
                assertThat(users.countByGlobalRoleAndEnabledTrue("ADMIN")).isEqualTo(1);
            } finally {
                releaseFirst.countDown();
            }
        }
    }

    @Test
    void sessionSchemaEnforcesUniqueIdsAttributeOwnershipAndLogoutCleanup() {
        String primaryId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        byte[] serializedAttribute = {0, 1, 2, 3};
        jdbc.update("""
                INSERT INTO SPRING_SESSION
                (PRIMARY_ID, SESSION_ID, CREATION_TIME, LAST_ACCESS_TIME, MAX_INACTIVE_INTERVAL, EXPIRY_TIME, PRINCIPAL_NAME)
                VALUES (?, ?, 1000, 1000, 1800, 1801000, 'Alice')
                """, primaryId, sessionId);
        jdbc.update("""
                INSERT INTO SPRING_SESSION_ATTRIBUTES (SESSION_PRIMARY_ID, ATTRIBUTE_NAME, ATTRIBUTE_BYTES)
                VALUES (?, 'SPRING_SECURITY_CONTEXT', ?)
                """, primaryId, serializedAttribute);
        assertThat(jdbc.queryForObject("SELECT ATTRIBUTE_BYTES FROM SPRING_SESSION_ATTRIBUTES", byte[].class))
                .containsExactly(serializedAttribute);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO SPRING_SESSION
                (PRIMARY_ID, SESSION_ID, CREATION_TIME, LAST_ACCESS_TIME, MAX_INACTIVE_INTERVAL, EXPIRY_TIME)
                VALUES (?, ?, 1000, 1000, 1800, 1801000)
                """, UUID.randomUUID().toString(), sessionId)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO SPRING_SESSION_ATTRIBUTES (SESSION_PRIMARY_ID, ATTRIBUTE_NAME, ATTRIBUTE_BYTES)
                VALUES (?, 'orphan', ?)
                """, UUID.randomUUID().toString(), serializedAttribute)).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("DELETE FROM SPRING_SESSION WHERE PRIMARY_ID = ?", primaryId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES", Long.class)).isZero();
    }

    private void insertUser(String username, String role) {
        jdbc.update("""
                INSERT INTO app_users (username, password_hash, display_name, global_role, created_at)
                VALUES (?, 'hash', 'Name', ?, ?)
                """, username, role, Timestamp.from(Instant.now()));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for concurrent transaction");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Concurrent transaction interrupted", interrupted);
        }
    }
}
