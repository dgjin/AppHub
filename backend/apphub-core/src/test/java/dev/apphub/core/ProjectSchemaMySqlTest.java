package dev.apphub.core;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Real MySQL constraint tests: Docker absence is a failure, not a skipped test.
 * An instance container gives every test a uniquely named, empty database, including
 * tests that commit competing transactions. No FK/trigger disabling or row cleanup.
 * Only Flyway connects as root; every fixture, metadata query and transaction uses
 * the ordinary container account. These tests do not exercise application authorization.
 */
@Testcontainers
class ProjectSchemaMySqlTest {
    private static final String DIGEST = "a".repeat(64);
    private static final Timestamp CREATED = Timestamp.valueOf("2025-01-02 03:04:05.123456");
    private static final Timestamp LATER = Timestamp.valueOf("2025-01-02 04:04:05.654321");
    private static final Set<String> TABLES = Set.of(
            "app_users", "audit_events", "SPRING_SESSION", "SPRING_SESSION_ATTRIBUTES",
            "project_roots", "projects", "project_members", "project_member_capabilities",
            "project_scripts", "script_versions", "tags", "project_tags", "user_favorites",
            "portal_configs", "portal_custom_apps", "portal_app_visits", "portal_app_likes",
            "project_configs", "config_versions", "project_secrets", "secret_versions",
            "config_version_secret_refs", "deployment_targets", "cleanup_plans", "cleanup_plan_items",
            "runner_instances", "execution_jobs", "service_instances", "releases", "deployments",
            "legacy_imports", "legacy_project_mappings", "legacy_records");

    @Container
    final MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            .withDatabaseName("project_schema_" + UUID.randomUUID().toString().replace("-", ""))
            .withUsername("apphub_test")
            .withPassword("isolated-test-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private long sequence = 100;
    private long user;
    private long otherUser;
    private long runner;
    private Project a;
    private Project b;

    @BeforeEach
    void connectAsOrdinaryUser() {
        dataSource = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)).startsWith("apphub_test@");
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).startsWith("8.4.");
    }

    @Test
    void emptyV1ThroughV6HasExactInventoryStorageTriggersAndStandardCompositeParentKeys() {
        Flyway flyway = flyway("6");
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(6);
        assertMigrationsCompleteAndRepeatable(flyway);
        assertThat(jdbc.queryForList("""
                SELECT TABLE_NAME FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history'
                """, String.class)).containsExactlyInAnyOrderElementsOf(TABLES);
        for (String table : TABLES) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)).isZero();
            assertThat(jdbc.queryForMap("""
                    SELECT ENGINE, TABLE_COLLATION FROM information_schema.TABLES
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?
                    """, table)).containsEntry("ENGINE", "InnoDB")
                    .containsEntry("TABLE_COLLATION", table.startsWith("SPRING_SESSION")
                            ? "utf8mb4_0900_as_cs" : "utf8mb4_0900_as_ci");
        }
        assertThat(jdbc.queryForList("""
                SELECT DATETIME_PRECISION FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history'
                  AND DATA_TYPE IN ('datetime', 'timestamp', 'time', 'date')
                """, Integer.class)).isNotEmpty().containsOnly(6);
        assertThat(jdbc.queryForList("""
                SELECT DATA_TYPE FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history'
                  AND DATA_TYPE IN ('datetime', 'timestamp', 'time', 'date')
                """, String.class)).containsOnly("datetime");
        assertThat(jdbc.queryForList("""
                SELECT COLLATION_NAME FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND COLUMN_NAME IN
                  ('path_hash', 'manifest_digest', 'content_digest', 'ciphertext_digest', 'artifact_digest',
                   'request_hash', 'state_digest', 'source_digest', 'source_path_hash')
                """, String.class)).isNotEmpty().containsOnly("ascii_bin");
        assertThat(jdbc.queryForList("""
                SELECT COLLATION_NAME FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND COLUMN_NAME IN
                  ('canonical_path', 'relative_path', 'cwd_relative_path', 'executable', 'storage_key',
                   'encryption_key_ref', 'field_key', 'identity_key', 'idempotency_scope', 'idempotency_key')
                """, String.class)).isNotEmpty().containsOnly("utf8mb4_0900_as_cs");
        for (String table : List.of("project_scripts", "project_secrets")) {
            assertThat(jdbc.queryForObject("""
                    SELECT COLLATION_NAME FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = 'name'
                    """, String.class, table)).isEqualTo("utf8mb4_0900_as_cs");
        }
        List<String> triggers = new ArrayList<>();
        for (String table : List.of("script_versions", "config_versions", "secret_versions",
                "config_version_secret_refs", "cleanup_plans", "cleanup_plan_items", "releases")) {
            String suffix = table.equals("releases") ? "_verified_immutable" : "_immutable";
            triggers.add("bu_" + table + suffix + ":" + table + ":UPDATE:BEFORE:ROW");
            triggers.add("bd_" + table + suffix + ":" + table + ":DELETE:BEFORE:ROW");
        }
        assertThat(jdbc.queryForList("""
                SELECT CONCAT(TRIGGER_NAME, ':', EVENT_OBJECT_TABLE, ':', EVENT_MANIPULATION,
                              ':', ACTION_TIMING, ':', ACTION_ORIENTATION)
                FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = DATABASE()
                """, String.class)).hasSize(14).containsExactlyInAnyOrderElementsOf(triggers);
        assertCompositeForeignKeys();
    }

    @Test
    void upgradingV3PreservesUsersAuditAndSessionBytesAndIsIdempotent() {
        assertThat(flyway("3").migrate().migrationsExecuted).isEqualTo(3);
        long account = insertUser("ExistingUser");
        jdbc.update("UPDATE app_users SET session_version = 7, version = 4, enabled = b'0' WHERE id = ?", account);
        String primaryId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();
        byte[] bytes = {0, 1, -1, 42, 0, 127};
        jdbc.update("""
                INSERT INTO SPRING_SESSION
                (PRIMARY_ID, SESSION_ID, CREATION_TIME, LAST_ACCESS_TIME, MAX_INACTIVE_INTERVAL, EXPIRY_TIME, PRINCIPAL_NAME)
                VALUES (?, ?, 1000, 2000, 1800, 1802000, 'ExistingUser')
                """, primaryId, sessionId);
        jdbc.update("""
                INSERT INTO SPRING_SESSION_ATTRIBUTES (SESSION_PRIMARY_ID, ATTRIBUTE_NAME, ATTRIBUTE_BYTES)
                VALUES (?, 'SPRING_SECURITY_CONTEXT', ?)
                """, primaryId, bytes);
        insert("audit_events", row("id", nextId(), "actor_id", account, "action", "AUTH_LOGIN",
                "target_type", "USER", "outcome", "SUCCESS", "created_at", CREATED));
        Map<String, Object> beforeUser = jdbc.queryForMap("SELECT * FROM app_users WHERE id = ?", account);
        Map<String, Object> beforeSession = jdbc.queryForMap("SELECT * FROM SPRING_SESSION WHERE PRIMARY_ID = ?", primaryId);
        Map<String, Object> beforeAudit = jdbc.queryForMap("SELECT * FROM audit_events");

        Flyway upgraded = flyway("6");
        assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(3);
        assertMigrationsCompleteAndRepeatable(upgraded);
        assertThat(jdbc.queryForMap("SELECT * FROM app_users WHERE id = ?", account)).isEqualTo(beforeUser);
        assertThat(jdbc.queryForMap("SELECT * FROM SPRING_SESSION WHERE PRIMARY_ID = ?", primaryId)).isEqualTo(beforeSession);
        assertThat(jdbc.queryForMap("SELECT * FROM audit_events")).isEqualTo(beforeAudit);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_users", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT ATTRIBUTE_BYTES FROM SPRING_SESSION_ATTRIBUTES
                WHERE SESSION_PRIMARY_ID = ? AND ATTRIBUTE_NAME = 'SPRING_SECURITY_CONTEXT'
                """, byte[].class, primaryId)).containsExactly(bytes);
    }

    @Test
    void allThreeVersionFamiliesEnforceOwnershipAndHeadsAndSecretRefsPinExactVersions() {
        migrateAndSeed();
        for (Family family : Family.values()) {
            Resource own = a.resource(family);
            Resource sibling = a.sibling(family);
            Resource foreign = b.resource(family);
            foreignKey("fk_" + family.headTable + "_current_version", () ->
                    jdbc.update("UPDATE " + family.headTable + " SET current_version_id = ? WHERE id = ?",
                            foreign.versionId, own.id));
            foreignKey("fk_" + family.headTable + "_current_version", () ->
                    jdbc.update("UPDATE " + family.headTable + " SET current_version_id = ? WHERE id = ?",
                            sibling.versionId, own.id));
            foreignKey("fk_" + family.versionTable + "_" + family.identity, () ->
                    insert(family.versionTable, versionRow(family, a.id, foreign.id, 2)));
            Map<String, Object> duplicateNumber = versionRow(family, a.id, own.id, 1);
            duplicate("uk_" + family.versionTable + "_number", () -> insert(family.versionTable, duplicateNumber));
            long second = insert(family.versionTable, versionRow(family, a.id, own.id, 2));
            assertThat(jdbc.update("UPDATE " + family.headTable
                    + " SET current_version_id = ?, version = version + 1 WHERE id = ? AND version = 1",
                    second, own.id)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT current_version_id FROM " + family.headTable + " WHERE id = ?",
                    Long.class, own.id)).isEqualTo(second);
        }
        check("ck_project_scripts_enabled_head", () -> insert("project_scripts",
                changed(identityRow(Family.SCRIPT, a.id), "enabled", true)));
        check("ck_project_configs_head", () -> insert("project_configs",
                changed(identityRow(Family.CONFIG, a.id), "version", 1)));
        check("ck_project_secrets_head", () -> insert("project_secrets",
                changed(identityRow(Family.SECRET, a.id), "version", 1)));
        insert("project_secrets", changed(identityRow(Family.SECRET, a.id), "version", 1, "deleted", true));

        Map<String, Object> reference = secretRef(a.id, a.config.versionId, a.secret.id, a.secret.versionId, "API_KEY");
        insert("config_version_secret_refs", reference);
        // The head has advanced, but a configuration must retain its originally selected secret version.
        assertThat(jdbc.queryForObject("""
                SELECT secret_version_id FROM config_version_secret_refs
                WHERE project_id = ? AND config_version_id = ? AND field_key = 'API_KEY'
                """, Long.class, a.id, a.config.versionId)).isEqualTo(a.secret.versionId);
        duplicate("PRIMARY", () -> insert("config_version_secret_refs", reference));
        foreignKey("fk_config_version_secret_refs_config", () -> insert("config_version_secret_refs",
                changed(reference, "config_version_id", b.config.versionId)));
        foreignKey("fk_config_version_secret_refs_secret", () -> insert("config_version_secret_refs",
                changed(reference, "field_key", "WRONG_IDENTITY", "secret_version_id", a.otherSecret.versionId)));
        foreignKey("fk_config_version_secret_refs_secret", () -> insert("config_version_secret_refs",
                changed(reference, "field_key", "CROSS_PROJECT", "secret_id", b.secret.id,
                        "secret_version_id", b.secret.versionId)));
        foreignKey("fk_config_version_secret_refs_secret", () -> insert("config_version_secret_refs",
                changed(reference, "field_key", "MISSING_VERSION", "secret_version_id", Long.MAX_VALUE)));
        assertThat(jdbc.queryForObject("SELECT DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s.%f') FROM script_versions WHERE id = ?",
                String.class, a.script.versionId)).isEqualTo("2025-01-02 03:04:05.123456");
    }

    @Test
    void jobsAcceptEveryValidTypeAndRejectNullAndUnrelatedReferenceCombinations() {
        migrateAndSeed();
        for (String type : List.of("SCAN", "COMMAND", "SERVICE", "STOP", "CLEANUP", "DEPLOY", "ROLLBACK", "HEALTH_CHECK")) {
            insert("execution_jobs", job(a, type));
        }
        insert("execution_jobs", changed(job(a, "STOP"), "target_id", a.target));
        insert("execution_jobs", changed(job(a, "COMMAND"), "config_version_id", a.config.versionId));
        insert("execution_jobs", changed(job(a, "SERVICE"), "config_version_id", a.config.versionId));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs", Long.class)).isEqualTo(11L);

        // An unknown type fails every type-dependent CHECK, so MySQL may name any one of them.
        checkOr(() -> insert("execution_jobs", changed(job(a, "COMMAND"), "type", "command")),
                "ck_execution_jobs_type", "ck_execution_jobs_script_refs", "ck_execution_jobs_target_ref",
                "ck_execution_jobs_build_start_refs", "ck_execution_jobs_config_ref");
        rejectJobCheck("COMMAND", "status", "not-a-status", "status");
        // Ownership and canonical idempotency scope are separate CHECKs that fail together here.
        checkOr(() -> insert("execution_jobs", changed(job(a, "SCAN"), "project_id", a.id)),
                "ck_execution_jobs_project_scope", "ck_execution_jobs_idempotency_scope");
        checkOr(() -> insert("execution_jobs", changed(job(a, "STOP"), "project_id", null)),
                "ck_execution_jobs_project_scope", "ck_execution_jobs_idempotency_scope");
        for (String type : List.of("COMMAND", "SERVICE")) {
            rejectJobCheck(type, "script_id", null, "script_refs");
            rejectJobCheck(type, "script_version_id", null, "script_refs");
            check("ck_execution_jobs_script_refs", () -> insert("execution_jobs",
                    changed(job(a, type), "script_id", null, "script_version_id", null)));
        }
        for (String type : List.of("SCAN", "STOP", "CLEANUP", "DEPLOY", "ROLLBACK", "HEALTH_CHECK")) {
            rejectJobCheck(type, "script_id", a.script.id, "script_refs");
            rejectJobCheck(type, "script_version_id", a.script.versionId, "script_refs");
        }
        for (String type : List.of("DEPLOY", "ROLLBACK", "HEALTH_CHECK")) {
            rejectJobCheck(type, "target_id", null, "target_ref");
        }
        for (String type : List.of("SCAN", "COMMAND", "SERVICE", "CLEANUP")) {
            rejectJobCheck(type, "target_id", a.target, "target_ref");
        }
        for (String type : List.of("DEPLOY", "ROLLBACK")) {
            rejectJobCheck(type, "build_script_version_id", null, "build_start_refs");
            rejectJobCheck(type, "start_script_version_id", null, "build_start_refs");
            rejectJobCheck(type, "config_version_id", null, "config_ref");
        }
        for (String type : List.of("SCAN", "COMMAND", "SERVICE", "STOP", "CLEANUP", "HEALTH_CHECK")) {
            rejectJobCheck(type, "build_script_version_id", a.script.versionId, "build_start_refs");
            rejectJobCheck(type, "start_script_version_id", a.otherScript.versionId, "build_start_refs");
        }
        for (String type : List.of("SCAN", "STOP", "CLEANUP", "HEALTH_CHECK")) {
            rejectJobCheck(type, "config_version_id", a.config.versionId, "config_ref");
        }
        rejectJobCheck("CLEANUP", "cleanup_plan_id", null, "cleanup_ref");
        for (String type : List.of("SCAN", "COMMAND", "SERVICE", "STOP", "DEPLOY", "ROLLBACK", "HEALTH_CHECK")) {
            rejectJobCheck(type, "cleanup_plan_id", a.plan, "cleanup_ref");
        }
        rejectJobCheck("COMMAND", "payload", "[]", "payload");
        rejectJobCheck("COMMAND", "idempotency_key", "not a key", "idempotency_key");
        rejectJobCheck("COMMAND", "request_hash", "A".repeat(64), "request_hash");
        rejectJobCheck("COMMAND", "trace_id", "", "trace");
        mysqlError(1048, "23000", "root_id", () -> insert("execution_jobs", changed(job(a, "SCAN"), "root_id", null)));
        mysqlError(1048, "23000", "idempotency_scope", () ->
                insert("execution_jobs", changed(job(a, "SCAN"), "idempotency_scope", null)));
    }

    @Test
    void jobForeignKeysRejectWrongProjectRootIdentityAndFrozenInputs() {
        migrateAndSeed();
        foreignKey("fk_execution_jobs_root", () -> insert("execution_jobs",
                changed(job(a, "SCAN"), "root_id", Long.MAX_VALUE, "idempotency_scope", "root:" + Long.MAX_VALUE)));
        foreignKey("fk_execution_jobs_project_root", () -> insert("execution_jobs",
                changed(job(a, "COMMAND"), "root_id", b.root)));
        foreignKey("fk_execution_jobs_script", () -> insert("execution_jobs",
                changed(job(a, "COMMAND"), "script_version_id", a.otherScript.versionId)));
        foreignKey("fk_execution_jobs_script", () -> insert("execution_jobs",
                changed(job(a, "SERVICE"), "script_id", b.script.id, "script_version_id", b.script.versionId)));
        foreignKey("fk_execution_jobs_script", () -> insert("execution_jobs",
                changed(job(a, "COMMAND"), "script_version_id", b.script.versionId)));
        foreignKey("fk_execution_jobs_target", () -> insert("execution_jobs",
                changed(job(a, "DEPLOY"), "target_id", b.target)));
        foreignKey("fk_execution_jobs_build", () -> insert("execution_jobs",
                changed(job(a, "DEPLOY"), "build_script_version_id", b.script.versionId)));
        foreignKey("fk_execution_jobs_start", () -> insert("execution_jobs",
                changed(job(a, "ROLLBACK"), "start_script_version_id", b.otherScript.versionId)));
        foreignKey("fk_execution_jobs_config", () -> insert("execution_jobs",
                changed(job(a, "COMMAND"), "config_version_id", b.config.versionId)));
        foreignKey("fk_execution_jobs_cleanup", () -> insert("execution_jobs",
                changed(job(a, "CLEANUP"), "cleanup_plan_id", b.plan)));
        long jobId = insert("execution_jobs", job(a, "COMMAND"));
        restricted("fk_execution_jobs_project_root", () -> jdbc.update("UPDATE projects SET root_id = ? WHERE id = ?", b.root, a.id));
        long newer = insert("script_versions", versionRow(Family.SCRIPT, a.id, a.script.id, 2));
        jdbc.update("UPDATE project_scripts SET current_version_id = ?, version = version + 1 WHERE id = ?", newer, a.script.id);
        assertThat(jdbc.queryForObject("SELECT script_version_id FROM execution_jobs WHERE id = ?", Long.class, jobId))
                .isEqualTo(a.script.versionId);
    }

    @Test
    void idempotencyDistinguishesRequesterScopeTypeAndKeyWithoutNullScanLoophole() {
        migrateAndSeed();
        Map<String, Object> scan = changed(job(a, "SCAN"), "idempotency_key", "same-key");
        insert("execution_jobs", scan);
        duplicate("uk_execution_jobs_idempotency", () -> insert("execution_jobs", changed(scan, "id", nextId())));
        insert("execution_jobs", changed(scan, "id", nextId(), "requested_by", otherUser));
        insert("execution_jobs", changed(scan, "id", nextId(), "idempotency_key", "different-key"));
        insert("execution_jobs", changed(scan, "id", nextId(), "root_id", b.root, "idempotency_scope", "root:" + b.root));
        check("ck_execution_jobs_idempotency_scope", () -> insert("execution_jobs",
                changed(job(a, "SCAN"), "idempotency_scope", "root:" + b.root)));
        check("ck_execution_jobs_idempotency_scope", () -> insert("execution_jobs",
                changed(job(a, "SCAN"), "idempotency_scope", "project:" + a.id)));
        check("ck_execution_jobs_idempotency_scope", () -> insert("execution_jobs",
                changed(job(a, "COMMAND"), "idempotency_scope", "project:" + b.id)));
        Map<String, Object> command = changed(job(a, "COMMAND"), "idempotency_key", "same-key");
        insert("execution_jobs", command);
        duplicate("uk_execution_jobs_idempotency", () -> insert("execution_jobs", changed(command, "id", nextId())));
        insert("execution_jobs", changed(job(a, "SERVICE"), "idempotency_key", "same-key"));
        insert("execution_jobs", changed(job(b, "COMMAND"), "idempotency_key", "same-key"));
        insert("execution_jobs", changed(command, "id", nextId(), "requested_by", otherUser));
        insert("execution_jobs", changed(command, "id", nextId(), "idempotency_key", "different-key"));
        // Four accepted root scans plus five accepted project-scoped jobs; the duplicates above were rejected.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE type = 'SCAN' AND project_id IS NULL", Long.class))
                .isEqualTo(4L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs", Long.class)).isEqualTo(9L);
    }

    @Test
    void leasesRequireOwnerDeadlineAndNonnegativeGenerations() {
        migrateAndSeed();
        long id = insert("execution_jobs", job(a, "COMMAND"));
        assertThat(jdbc.update("""
                UPDATE execution_jobs SET lease_owner = 'runner-a', lease_until = ?, lease_generation = 1 WHERE id = ?
                """, LATER, id)).isEqualTo(1);
        check("ck_execution_jobs_lease", () -> jdbc.update("UPDATE execution_jobs SET lease_until = NULL WHERE id = ?", id));
        check("ck_execution_jobs_lease", () -> jdbc.update("UPDATE execution_jobs SET lease_owner = NULL WHERE id = ?", id));
        check("ck_execution_jobs_lease", () -> jdbc.update("UPDATE execution_jobs SET lease_owner = '' WHERE id = ?", id));
        check("ck_execution_jobs_lease_generation", () -> jdbc.update("UPDATE execution_jobs SET lease_generation = -1 WHERE id = ?", id));
        foreignKey("fk_execution_jobs_lease_owner", () -> jdbc.update("UPDATE execution_jobs SET lease_owner = 'missing-runner' WHERE id = ?", id));
        check("ck_runner_instances_generation", () -> jdbc.update("UPDATE runner_instances SET generation = -1 WHERE id = ?", runner));
        mysqlError(1048, "23000", "lease_generation", () -> jdbc.update("UPDATE execution_jobs SET lease_generation = NULL WHERE id = ?", id));
        assertThat(jdbc.update("UPDATE execution_jobs SET lease_owner = NULL, lease_until = NULL, lease_generation = 2 WHERE id = ?", id))
                .isEqualTo(1);
        rejectJobCheck("COMMAND", "lease_owner", "runner-a", "lease");
        rejectJobCheck("COMMAND", "lease_until", LATER, "lease");
    }

    @Test
    void cleanupPlansAreConsumedOnceAndItemsMustBelongToTheSameProject() {
        migrateAndSeed();
        insert("cleanup_plan_items", cleanupItem(a.id, a.plan, 0));
        foreignKey("fk_cleanup_plan_items_plan", () -> insert("cleanup_plan_items", cleanupItem(a.id, b.plan, 0)));
        duplicate("PRIMARY", () -> insert("cleanup_plan_items", cleanupItem(a.id, a.plan, 0)));
        check("ck_cleanup_plan_items_measurement", () -> insert("cleanup_plan_items",
                changed(cleanupItem(a.id, a.plan, 1), "object_identity", null)));
        insert("cleanup_plan_items", changed(cleanupItem(a.id, a.plan, 1), "object_identity", null,
                "state_digest", null, "estimated_bytes", null, "error_code", "UNREADABLE"));
        long consumed = insert("execution_jobs", job(a, "CLEANUP"));
        duplicate("uk_execution_jobs_cleanup_plan", () -> insert("execution_jobs", job(a, "CLEANUP")));
        duplicate("uk_execution_jobs_cleanup_plan", () -> insert("execution_jobs",
                changed(job(a, "CLEANUP"), "requested_by", otherUser)));
        jdbc.update("UPDATE execution_jobs SET status = 'FAILED' WHERE id = ?", consumed);
        duplicate("uk_execution_jobs_cleanup_plan", () -> insert("execution_jobs", job(a, "CLEANUP")));
        long freshPlan = insert("cleanup_plans", planRow(a.id));
        insert("execution_jobs", changed(job(a, "CLEANUP"), "cleanup_plan_id", freshPlan));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_jobs WHERE cleanup_plan_id = ?", Long.class, a.plan)).isEqualTo(1L);
    }

    @Test
    void deploymentGraphRejectsCrossProjectReferencesIncludingServicesWithoutTargets() {
        migrateAndSeed();
        Graph own = graph(a, a.target);
        Graph foreign = graph(b, b.target);
        foreignKey("fk_deployment_targets_build", () -> jdbc.update("UPDATE deployment_targets SET build_script_version_id = ? WHERE id = ?",
                b.script.versionId, a.target));
        foreignKey("fk_deployment_targets_start", () -> jdbc.update("UPDATE deployment_targets SET start_script_version_id = ? WHERE id = ?",
                b.otherScript.versionId, a.target));
        foreignKey("fk_deployment_targets_active_release", () -> jdbc.update("UPDATE deployment_targets SET active_release_id = ? WHERE id = ?",
                foreign.release, a.target));
        foreignKey("fk_deployment_targets_active_job", () -> jdbc.update("UPDATE deployment_targets SET active_job_id = ? WHERE id = ?",
                foreign.job, a.target));
        foreignKey("fk_service_instances_target", () -> insert("service_instances", serviceRow(a.id, b.target, own.job)));
        foreignKey("fk_service_instances_job", () -> insert("service_instances", serviceRow(a.id, null, foreign.job)));
        foreignKey("fk_releases_target", () -> insert("releases", releaseRow(a, b.target)));
        foreignKey("fk_releases_build", () -> insert("releases", changed(releaseRow(a, a.target), "build_script_version_id", b.script.versionId)));
        foreignKey("fk_releases_start", () -> insert("releases", changed(releaseRow(a, a.target), "start_script_version_id", b.otherScript.versionId)));
        foreignKey("fk_releases_config", () -> insert("releases", changed(releaseRow(a, a.target), "config_version_id", b.config.versionId)));

        Map<String, Object> deployment = deploymentRow(a, own);
        // Updates preserve a valid baseline and avoid unrelated job uniqueness failures.
        long deploymentId = insert("deployments", deployment);
        // Re-pointing the target breaks every target-scoped deployment reference, not just one of them.
        foreignKeyOr(() -> jdbc.update("UPDATE deployments SET target_id = ? WHERE id = ?", b.target, deploymentId),
                "fk_deployments_target", "fk_deployments_job", "fk_deployments_job_service",
                "fk_deployments_service", "fk_deployments_release", "fk_deployments_release_config");
        foreignKey("fk_deployments_job", () -> jdbc.update("UPDATE deployments SET job_id = ? WHERE id = ?", foreign.job, deploymentId));
        foreignKeyOr(() -> jdbc.update("UPDATE deployments SET service_instance_id = ? WHERE id = ?", foreign.service, deploymentId),
                "fk_deployments_service", "fk_deployments_job_service");
        foreignKey("fk_deployments_release", () -> jdbc.update("UPDATE deployments SET release_id = ? WHERE id = ?", foreign.release, deploymentId));
        foreignKey("fk_deployments_previous_release", () -> jdbc.update("UPDATE deployments SET previous_release_id = ? WHERE id = ?", foreign.release, deploymentId));
        // Null release isolates the config FK instead of also violating release/config binding.
        foreignKey("fk_deployments_config", () -> jdbc.update("UPDATE deployments SET release_id = NULL, config_version_id = ? WHERE id = ?",
                b.config.versionId, deploymentId));
        long ordinaryJob = insert("execution_jobs", job(a, "SERVICE"));
        insert("service_instances", serviceRow(a.id, null, ordinaryJob));
    }

    @Test
    void deploymentGraphRejectsSameProjectWrongTargetReleaseConfigAndServiceJob() {
        migrateAndSeed();
        Graph first = graph(a, a.target);
        Graph otherTarget = graph(a, a.otherTarget);
        Graph sameTargetOtherJob = graph(a, a.target);
        assertThat(jdbc.update("UPDATE deployment_targets SET active_release_id = ?, active_job_id = ? WHERE id = ?",
                first.release, first.job, a.target)).isEqualTo(1);
        foreignKey("fk_deployment_targets_active_release", () -> jdbc.update("UPDATE deployment_targets SET active_release_id = ? WHERE id = ?",
                otherTarget.release, a.target));
        foreignKey("fk_deployment_targets_active_job", () -> jdbc.update("UPDATE deployment_targets SET active_job_id = ? WHERE id = ?",
                otherTarget.job, a.target));
        foreignKey("fk_service_instances_target_job", () -> insert("service_instances", serviceRow(a.id, a.target, otherTarget.job)));
        long ordinaryJob = insert("execution_jobs", job(a, "SERVICE"));
        foreignKey("fk_service_instances_target_job", () -> insert("service_instances", serviceRow(a.id, a.target, ordinaryJob)));

        long deploymentId = insert("deployments", deploymentRow(a, first));
        foreignKey("fk_deployments_job", () -> jdbc.update("UPDATE deployments SET job_id = ? WHERE id = ?", otherTarget.job, deploymentId));
        // The instance belongs to another target of the same project, so both service bindings reject it.
        foreignKeyOr(() -> jdbc.update("UPDATE deployments SET service_instance_id = ? WHERE id = ?", otherTarget.service, deploymentId),
                "fk_deployments_service", "fk_deployments_job_service");
        foreignKey("fk_deployments_release", () -> jdbc.update("UPDATE deployments SET release_id = ? WHERE id = ?", otherTarget.release, deploymentId));
        foreignKey("fk_deployments_previous_release", () -> jdbc.update("UPDATE deployments SET previous_release_id = ? WHERE id = ?", otherTarget.release, deploymentId));
        foreignKey("fk_deployments_release_config", () -> jdbc.update("UPDATE deployments SET config_version_id = ? WHERE id = ?",
                a.otherConfig.versionId, deploymentId));
        foreignKey("fk_deployments_job_service", () -> jdbc.update("UPDATE deployments SET service_instance_id = ? WHERE id = ?",
                sameTargetOtherJob.service, deploymentId));
        foreignKey("fk_deployments_job_service", () -> jdbc.update("UPDATE deployments SET job_id = ? WHERE id = ?",
                sameTargetOtherJob.job, deploymentId));
        mysqlError(1048, "23000", "config_version_id", () -> jdbc.update("UPDATE deployments SET config_version_id = NULL WHERE id = ?", deploymentId));
        duplicate("uk_deployments_job", () -> insert("deployments", deploymentRow(a, first)));
        assertThat(jdbc.update("UPDATE deployments SET previous_release_id = ? WHERE id = ?", sameTargetOtherJob.release, deploymentId)).isEqualTo(1);
        Map<String, Object> rollback = changed(deploymentRow(a, sameTargetOtherJob), "operation", "ROLLBACK", "previous_release_id", first.release);
        insert("deployments", rollback);
        Map<String, Object> pending = changed(deploymentRow(a, otherTarget), "release_id", null, "service_instance_id", null);
        insert("deployments", pending);
    }

    @Test
    void immutableRowsRejectChangedAndUnchangedUpdatesAndDeletesAndReleasesFinalizeOnlyOnce() {
        migrateAndSeed();
        insert("config_version_secret_refs", secretRef(a.id, a.config.versionId, a.secret.id, a.secret.versionId, "API_KEY"));
        insert("cleanup_plan_items", cleanupItem(a.id, a.plan, 0));
        for (Family family : Family.values()) {
            long id = a.resource(family).versionId;
            immutable(() -> jdbc.update("UPDATE " + family.versionTable + " SET storage_key = 'different' WHERE id = ?", id));
            immutable(() -> jdbc.update("UPDATE " + family.versionTable + " SET storage_key = storage_key WHERE id = ?", id));
            immutable(() -> jdbc.update("DELETE FROM " + family.versionTable + " WHERE id = ?", id));
        }
        immutable(() -> jdbc.update("UPDATE config_version_secret_refs SET field_key = 'OTHER' WHERE project_id = ?", a.id));
        immutable(() -> jdbc.update("UPDATE config_version_secret_refs SET field_key = field_key WHERE project_id = ?", a.id));
        immutable(() -> jdbc.update("DELETE FROM config_version_secret_refs WHERE project_id = ?", a.id));
        immutable(() -> jdbc.update("UPDATE cleanup_plans SET estimated_bytes = 99 WHERE id = ?", a.plan));
        immutable(() -> jdbc.update("UPDATE cleanup_plans SET estimated_bytes = estimated_bytes WHERE id = ?", a.plan));
        immutable(() -> jdbc.update("DELETE FROM cleanup_plans WHERE id = ?", a.plan));
        immutable(() -> jdbc.update("UPDATE cleanup_plan_items SET estimated_bytes = 99 WHERE plan_id = ?", a.plan));
        immutable(() -> jdbc.update("UPDATE cleanup_plan_items SET estimated_bytes = estimated_bytes WHERE plan_id = ?", a.plan));
        immutable(() -> jdbc.update("DELETE FROM cleanup_plan_items WHERE plan_id = ?", a.plan));
        for (Family family : Family.values()) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + family.versionTable + " WHERE id = ?",
                    Long.class, a.resource(family).versionId)).isEqualTo(1L);
        }

        long release = insert("releases", releaseRow(a, a.target));
        assertThat(jdbc.update("UPDATE releases SET storage_key = 'final-artifact' WHERE id = ?", release)).isEqualTo(1);
        assertThat(jdbc.update("UPDATE releases SET verified = b'1', artifact_digest = ? WHERE id = ?", "b".repeat(64), release)).isEqualTo(1);
        immutable(() -> jdbc.update("UPDATE releases SET storage_key = 'edited' WHERE id = ?", release));
        immutable(() -> jdbc.update("UPDATE releases SET verified = b'1' WHERE id = ?", release));
        immutable(() -> jdbc.update("UPDATE releases SET verified = b'0' WHERE id = ?", release));
        immutable(() -> jdbc.update("DELETE FROM releases WHERE id = ?", release));
        assertThat(jdbc.queryForObject("SELECT storage_key FROM releases WHERE id = ?", String.class, release)).isEqualTo("final-artifact");
        assertThat(jdbc.queryForObject("SELECT verified FROM releases WHERE id = ?", Boolean.class, release)).isTrue();
        long disposable = insert("releases", releaseRow(a, a.target));
        assertThat(jdbc.update("DELETE FROM releases WHERE id = ?", disposable)).isEqualTo(1);
    }

    @Test
    void legacyRecordsStayUnverifiedAndHistoricalParentsUseRestrictNotCascade() {
        migrateAndSeed();
        long importId = insert("legacy_imports", row("id", nextId(), "source_digest", DIGEST, "requested_by", user,
                "status", "SUCCEEDED", "summary", "{}", "created_at", CREATED));
        Map<String, Object> legacy = row("id", nextId(), "import_id", importId, "project_id", a.id,
                "source_record_id", "old-1", "kind", "DEPLOYMENT", "payload", "{}", "created_at", CREATED);
        long recordId = insert("legacy_records", legacy);
        assertThat(jdbc.queryForObject("SELECT verified FROM legacy_records WHERE id = ?", Boolean.class, recordId)).isFalse();
        check("ck_legacy_records_unverified", () -> insert("legacy_records",
                changed(legacy, "id", nextId(), "source_record_id", "old-2", "verified", true)));
        check("ck_legacy_records_unverified", () -> jdbc.update("UPDATE legacy_records SET verified = b'1' WHERE id = ?", recordId));
        restricted("fk_legacy_records_import", () -> jdbc.update("DELETE FROM legacy_imports WHERE id = ?", importId));
        // History is RESTRICT everywhere; the only DELETE cascades are the ownership rows of a
        // physically deletable curated portal app (data-model: 手工应用可被物理删除并级联清理
        // 其访问与点赞明细). UPDATE never cascades anywhere.
        Set<String> ownershipCascades = Set.of("fk_portal_app_visits_custom_app",
                "fk_portal_app_likes_custom_app");
        List<Map<String, Object>> rules = jdbc.queryForList("""
                SELECT CONSTRAINT_NAME, DELETE_RULE, UPDATE_RULE FROM information_schema.REFERENTIAL_CONSTRAINTS
                WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME <> 'SPRING_SESSION_ATTRIBUTES'
                """);
        assertThat(rules).isNotEmpty();
        List<String> cascading = new ArrayList<>();
        for (Map<String, Object> rule : rules) {
            String constraintName = (String) rule.get("CONSTRAINT_NAME");
            assertThat(rule.get("UPDATE_RULE")).as("update rule of %s", constraintName).isEqualTo("RESTRICT");
            if (ownershipCascades.contains(constraintName)) {
                cascading.add(constraintName);
                assertThat(rule.get("DELETE_RULE")).as("delete rule of %s", constraintName).isEqualTo("CASCADE");
            } else {
                assertThat(rule.get("DELETE_RULE")).as("delete rule of %s", constraintName).isEqualTo("RESTRICT");
            }
        }
        assertThat(cascading).containsExactlyInAnyOrderElementsOf(ownershipCascades);
        // The ownership cascade removes exactly the deleted app's interaction rows; project,
        // creator, visitor and liker references stay protected by RESTRICT.
        long curator = insertUser("curator");
        long visitor = insertUser("visitor");
        long liker = insertUser("liker");
        long manualApp = insert("portal_custom_apps", row("id", nextId(), "name", "Manual portal entry",
                "description", "Curated app", "url", "https://example.com/tool", "category", "tools",
                "icon_type", "AUTO", "created_by", curator, "version", 0, "created_at", CREATED,
                "updated_at", CREATED));
        long visitedProject = insertProject(a.root, "visited-project");
        long projectVisit = insert("portal_app_visits", row("id", nextId(), "project_id", visitedProject,
                "user_id", visitor, "visited_at", CREATED));
        long manualVisit = insert("portal_app_visits", row("id", nextId(), "custom_app_id", manualApp,
                "user_id", visitor, "visited_at", LATER));
        long manualLike = insert("portal_app_likes", row("id", nextId(), "custom_app_id", manualApp,
                "user_id", liker, "created_at", CREATED));
        restricted("fk_portal_app_visits_project", () ->
                jdbc.update("DELETE FROM projects WHERE id = ?", visitedProject));
        restricted("fk_portal_app_visits_user", () -> jdbc.update("DELETE FROM app_users WHERE id = ?", visitor));
        restricted("fk_portal_app_likes_user", () -> jdbc.update("DELETE FROM app_users WHERE id = ?", liker));
        restricted("fk_portal_custom_apps_creator", () -> jdbc.update("DELETE FROM app_users WHERE id = ?", curator));
        assertThat(jdbc.update("DELETE FROM portal_custom_apps WHERE id = ?", manualApp)).isEqualTo(1);
        assertThat(count("portal_app_visits", projectVisit)).isEqualTo(1L);
        assertThat(count("portal_app_visits", manualVisit)).isZero();
        assertThat(count("portal_app_likes", manualLike)).isZero();
        for (Family family : Family.values()) {
            Resource resource = a.resource(family);
            restricted("fk_" + family.versionTable + "_" + family.identity, () ->
                    jdbc.update("DELETE FROM " + family.headTable + " WHERE id = ?", resource.id));
        }
        Graph graph = graph(a, a.target);
        long deployment = insert("deployments", deploymentRow(a, graph));
        // Use unverified releases here: FK rejection must not be masked by the immutable trigger.
        restricted("fk_deployments_release", () -> jdbc.update("DELETE FROM releases WHERE id = ?", graph.release));
        restricted("fk_deployments_service", () -> jdbc.update("DELETE FROM service_instances WHERE id = ?", graph.service));
        mysqlError(1451, "23000", "fk_", () -> jdbc.update("DELETE FROM execution_jobs WHERE id = ?", graph.job));
        mysqlError(1451, "23000", "fk_", () -> jdbc.update("DELETE FROM deployment_targets WHERE id = ?", a.target));
        long historyOnlyProject = insertProject(a.root, "history-only");
        insert("audit_events", row("id", nextId(), "project_id", historyOnlyProject, "actor_id", user,
                "action", "PROJECT_ARCHIVE", "target_type", "PROJECT", "outcome", "SUCCESS", "created_at", CREATED));
        restricted("fk_audit_events_project", () -> jdbc.update("DELETE FROM projects WHERE id = ?", historyOnlyProject));
        jdbc.update("UPDATE projects SET archived = b'1' WHERE id = ?", a.id);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deployments WHERE id = ?", Long.class, deployment)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM legacy_records WHERE id = ?", Long.class, recordId)).isEqualTo(1L);
    }

    @Test
    void headCreationAndVersionAppendRollBackAtomicallyAndStaleCasLeavesNoVersion() throws Exception {
        migrateAndSeed();
        for (Family family : Family.values()) {
            Map<String, Object> identity = identityRow(family, a.id);
            long id = (Long) identity.get("id");
            Map<String, Object> version = versionRow(family, a.id, id, 1);
            long versionId = (Long) version.get("id");
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                insert(connection, family.headTable, identity);
                insert(connection, family.versionTable, version);
                assertThat(update(connection, "UPDATE " + family.headTable
                        + " SET current_version_id = ?, version = 1 WHERE id = ? AND version = 0", versionId, id)).isEqualTo(1);
                connection.rollback();
            }
            assertThat(count(family.headTable, id)).isZero();
            assertThat(count(family.versionTable, versionId)).isZero();

            Resource existing = a.resource(family);
            Map<String, Object> winner = versionRow(family, a.id, existing.id, 2);
            long winnerId = (Long) winner.get("id");
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                insert(connection, family.versionTable, winner);
                assertThat(cas(connection, family, existing.id, winnerId, 1)).isEqualTo(1);
                connection.commit();
            }
            Map<String, Object> loser = versionRow(family, a.id, existing.id, 3);
            long loserId = (Long) loser.get("id");
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                insert(connection, family.versionTable, loser);
                assertThat(cas(connection, family, existing.id, loserId, 1)).isZero();
                connection.rollback();
            }
            assertThat(count(family.versionTable, winnerId)).isEqualTo(1L);
            assertThat(count(family.versionTable, loserId)).isZero();
            assertHead(family, existing.id, winnerId, 2);
        }
    }

    @Test
    void concurrentHeadCasHasOneWinnerAndRechecksTheStalePredicateAfterTheLockWait() throws Exception {
        migrateAndSeed();
        for (Family family : Family.values()) {
            Resource resource = a.resource(family);
            long firstVersion = insert(family.versionTable, versionRow(family, a.id, resource.id, 2));
            long secondVersion = insert(family.versionTable, versionRow(family, a.id, resource.id, 3));
            // Both candidate versions exist; this isolates actual competing head UPDATEs from
            // the shared parent locks acquired by version insertion. Atomic append is tested above.
            try (Connection first = dataSource.getConnection(); Connection second = dataSource.getConnection()) {
                first.setAutoCommit(false);
                second.setAutoCommit(false);
                update(first, "SET SESSION innodb_lock_wait_timeout = 5");
                update(second, "SET SESSION innodb_lock_wait_timeout = 5");
                assertThat(readHeadVersion(first, family, resource.id)).isEqualTo(1);
                assertThat(readHeadVersion(second, family, resource.id)).isEqualTo(1);
                CountDownLatch attempting = new CountDownLatch(1);
                try (var executor = Executors.newSingleThreadExecutor()) {
                    try {
                        assertThat(cas(first, family, resource.id, firstVersion, 1)).isEqualTo(1);
                        var competing = executor.submit(() -> {
                            attempting.countDown();
                            try {
                                return cas(second, family, resource.id, secondVersion, 1);
                            } finally {
                                second.rollback();
                            }
                        });
                        assertThat(attempting.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThatThrownBy(() -> competing.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                        first.commit();
                        assertThat(competing.get(10, TimeUnit.SECONDS)).isZero();
                    } finally {
                        first.rollback(); // Also releases the lock if a test assertion fails.
                    }
                }
            }
            assertHead(family, resource.id, firstVersion, 2);
        }
    }

    private void assertCompositeForeignKeys() {
        Set<String> expected = Set.of(
                "script_versions(project_id,script_id)->project_scripts(project_id,id)",
                "config_versions(project_id,config_id)->project_configs(project_id,id)",
                "secret_versions(project_id,secret_id)->project_secrets(project_id,id)",
                "project_scripts(project_id,id,current_version_id)->script_versions(project_id,script_id,id)",
                "project_configs(project_id,id,current_version_id)->config_versions(project_id,config_id,id)",
                "project_secrets(project_id,id,current_version_id)->secret_versions(project_id,secret_id,id)",
                "config_version_secret_refs(project_id,config_version_id)->config_versions(project_id,id)",
                "config_version_secret_refs(project_id,secret_id,secret_version_id)->secret_versions(project_id,secret_id,id)",
                "deployment_targets(project_id,build_script_version_id)->script_versions(project_id,id)",
                "deployment_targets(project_id,start_script_version_id)->script_versions(project_id,id)",
                "deployment_targets(project_id,id,active_release_id)->releases(project_id,target_id,id)",
                "deployment_targets(project_id,id,active_job_id)->execution_jobs(project_id,target_id,id)",
                "cleanup_plan_items(project_id,plan_id)->cleanup_plans(project_id,id)",
                "execution_jobs(project_id,root_id)->projects(id,root_id)",
                "execution_jobs(project_id,target_id)->deployment_targets(project_id,id)",
                "execution_jobs(project_id,script_id,script_version_id)->script_versions(project_id,script_id,id)",
                "execution_jobs(project_id,build_script_version_id)->script_versions(project_id,id)",
                "execution_jobs(project_id,start_script_version_id)->script_versions(project_id,id)",
                "execution_jobs(project_id,config_version_id)->config_versions(project_id,id)",
                "execution_jobs(project_id,cleanup_plan_id)->cleanup_plans(project_id,id)",
                "service_instances(project_id,target_id)->deployment_targets(project_id,id)",
                "service_instances(project_id,job_id)->execution_jobs(project_id,id)",
                "service_instances(project_id,target_id,job_id)->execution_jobs(project_id,target_id,id)",
                "releases(project_id,target_id)->deployment_targets(project_id,id)",
                "releases(project_id,build_script_version_id)->script_versions(project_id,id)",
                "releases(project_id,start_script_version_id)->script_versions(project_id,id)",
                "releases(project_id,config_version_id)->config_versions(project_id,id)",
                "deployments(project_id,target_id)->deployment_targets(project_id,id)",
                "deployments(project_id,target_id,job_id)->execution_jobs(project_id,target_id,id)",
                "deployments(project_id,target_id,service_instance_id)->service_instances(project_id,target_id,id)",
                "deployments(project_id,target_id,job_id,service_instance_id)->service_instances(project_id,target_id,job_id,id)",
                "deployments(project_id,target_id,release_id)->releases(project_id,target_id,id)",
                "deployments(project_id,target_id,release_id,config_version_id)->releases(project_id,target_id,id,config_version_id)",
                "deployments(project_id,config_version_id)->config_versions(project_id,id)",
                "deployments(project_id,target_id,previous_release_id)->releases(project_id,target_id,id)");
        List<Map<String, Object>> keys = jdbc.queryForList("""
                SELECT k.TABLE_NAME AS child_table, k.CONSTRAINT_NAME AS fk_name,
                       k.REFERENCED_TABLE_NAME AS parent_table, r.UNIQUE_CONSTRAINT_NAME AS parent_key,
                       GROUP_CONCAT(k.COLUMN_NAME ORDER BY k.ORDINAL_POSITION SEPARATOR ',') AS child_columns,
                       GROUP_CONCAT(k.REFERENCED_COLUMN_NAME ORDER BY k.ORDINAL_POSITION SEPARATOR ',') AS parent_columns
                FROM information_schema.KEY_COLUMN_USAGE k
                JOIN information_schema.REFERENTIAL_CONSTRAINTS r
                  ON r.CONSTRAINT_SCHEMA = k.CONSTRAINT_SCHEMA AND r.CONSTRAINT_NAME = k.CONSTRAINT_NAME
                 AND r.TABLE_NAME = k.TABLE_NAME
                WHERE k.CONSTRAINT_SCHEMA = DATABASE() AND k.REFERENCED_TABLE_NAME IS NOT NULL
                GROUP BY k.TABLE_NAME, k.CONSTRAINT_NAME, k.REFERENCED_TABLE_NAME, r.UNIQUE_CONSTRAINT_NAME
                HAVING COUNT(*) > 1
                """);
        List<String> actual = new ArrayList<>();
        for (Map<String, Object> key : keys) {
            actual.add(key.get("child_table") + "(" + key.get("child_columns") + ")->"
                    + key.get("parent_table") + "(" + key.get("parent_columns") + ")");
            List<Map<String, Object>> columns = jdbc.queryForList("""
                    SELECT COLUMN_NAME, NON_UNIQUE, SUB_PART FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ? ORDER BY SEQ_IN_INDEX
                    """, key.get("parent_table"), key.get("parent_key"));
            assertThat(columns).as("exact unique parent index for %s", key.get("fk_name")).isNotEmpty();
            List<String> parentColumns = new ArrayList<>();
            for (Map<String, Object> column : columns) {
                assertThat(((Number) column.get("NON_UNIQUE")).intValue()).isZero();
                assertThat(column.get("SUB_PART")).isNull();
                parentColumns.add((String) column.get("COLUMN_NAME"));
            }
            // Equality (not prefix containment) also checks the referenced index's column order.
            assertThat(String.join(",", parentColumns)).as("parent key for %s", key.get("fk_name"))
                    .isEqualTo(key.get("parent_columns"));
        }
        assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
    }

    private Flyway flyway(String target) {
        return Flyway.configure().dataSource(mysql.getJdbcUrl(), "root", mysql.getPassword())
                .locations("classpath:db/migration").target(target).cleanDisabled(true).load();
    }

    private void assertMigrationsCompleteAndRepeatable(Flyway flyway) {
        assertThat(flyway.info().applied()).hasSize(6);
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
    }

    private void migrateAndSeed() {
        assertThat(flyway("6").migrate().migrationsExecuted).isEqualTo(6);
        user = insertUser("creator");
        otherUser = insertUser("other-requester");
        runner = insert("runner_instances", row("id", nextId(), "identity_key", "runner-a", "generation", 0,
                "started_at", CREATED, "heartbeat_at", CREATED, "status", "RUNNING"));
        a = project("a");
        b = project("b");
    }

    private long insertUser(String name) {
        return insert("app_users", row("id", nextId(), "username", name, "password_hash", "test-hash",
                "display_name", name, "global_role", "ADMIN", "created_at", CREATED));
    }

    private Project project(String name) {
        long root = insert("project_roots", row("id", nextId(), "name", "root-" + name,
                "canonical_path", "/test/" + name, "path_hash", digest(), "created_by", user));
        long project = insertProject(root, name);
        Resource script = resource(Family.SCRIPT, project);
        Resource otherScript = resource(Family.SCRIPT, project);
        Resource config = resource(Family.CONFIG, project);
        Resource otherConfig = resource(Family.CONFIG, project);
        Resource secret = resource(Family.SECRET, project);
        Resource otherSecret = resource(Family.SECRET, project);
        long target = insert("deployment_targets", targetRow(project, script.versionId, otherScript.versionId, "DEVELOPMENT"));
        long otherTarget = insert("deployment_targets", targetRow(project, script.versionId, otherScript.versionId, "STAGING"));
        long plan = insert("cleanup_plans", planRow(project));
        return new Project(root, project, script, otherScript, config, otherConfig, secret, otherSecret, target, otherTarget, plan);
    }

    private long insertProject(long root, String name) {
        return insert("projects", row("id", nextId(), "root_id", root, "name", name,
                "relative_path", name, "path_hash", digest()));
    }

    private Resource resource(Family family, long project) {
        long identity = insert(family.headTable, identityRow(family, project));
        long version = insert(family.versionTable, versionRow(family, project, identity, 1));
        jdbc.update("UPDATE " + family.headTable + " SET current_version_id = ?, version = 1 WHERE id = ?", version, identity);
        return new Resource(identity, version);
    }

    private Map<String, Object> identityRow(Family family, long project) {
        long id = nextId();
        Map<String, Object> result = row("id", id, "project_id", project);
        switch (family) {
            case SCRIPT -> result.putAll(row("name", "script-" + id, "display_name", "Script " + id));
            case CONFIG -> result.putAll(row("relative_path", "config-" + id + ".json", "path_hash", digest()));
            case SECRET -> result.put("name", "SECRET_" + id);
        }
        return result;
    }

    private Map<String, Object> versionRow(Family family, long project, long identity, long number) {
        long id = nextId();
        Map<String, Object> result = row("id", id, "project_id", project, family.identity + "_id", identity,
                "version_no", number, "storage_key", "versions/" + id, "created_by", user, "created_at", CREATED);
        switch (family) {
            case SCRIPT -> result.putAll(row("executable", "/usr/bin/true", "args_template", "[]", "parameter_schema", "{}",
                    "cwd_relative_path", ".", "kind", "COMMAND", "sensitive_category", "GENERAL", "timeout_seconds", 30,
                    "manifest_digest", DIGEST));
            case CONFIG -> result.put("content_digest", DIGEST);
            case SECRET -> result.putAll(row("ciphertext_digest", DIGEST, "encryption_key_ref", "test-key-reference"));
        }
        return result;
    }

    private Map<String, Object> targetRow(long project, long build, long start, String environment) {
        return row("id", nextId(), "project_id", project, "environment", environment, "driver", "LOCAL_PROCESS",
                "build_script_version_id", build, "start_script_version_id", start, "artifact_path", "dist/app",
                "port", 8080, "health_path", "/health", "health_timeout_seconds", 30);
    }

    private Map<String, Object> planRow(long project) {
        return row("id", nextId(), "project_id", project, "created_by", user, "version", DIGEST,
                "project_version", 0, "estimated_bytes", 0, "created_at", CREATED, "expires_at", LATER);
    }

    private Map<String, Object> cleanupItem(long project, long plan, int number) {
        return row("project_id", project, "plan_id", plan, "item_no", number, "target", "BUILD_CACHE",
                "relative_path", "cache/item-" + number, "object_identity", "inode-" + number,
                "state_digest", DIGEST, "referenced_versions", "[]", "estimated_bytes", 0);
    }

    private Map<String, Object> secretRef(long project, long configVersion, long secret, long secretVersion, String field) {
        return row("project_id", project, "config_version_id", configVersion, "field_key", field,
                "secret_id", secret, "secret_version_id", secretVersion);
    }

    private Map<String, Object> job(Project project, String type) {
        long id = nextId();
        boolean scan = type.equals("SCAN");
        Map<String, Object> result = row("id", id, "project_id", scan ? null : project.id, "root_id", project.root,
                "type", type, "payload", "{}", "requested_by", user,
                "idempotency_scope", scan ? "root:" + project.root : "project:" + project.id,
                "idempotency_key", "job-" + id, "request_hash", DIGEST, "trace_id", "trace-" + id, "created_at", CREATED);
        switch (type) {
            case "COMMAND", "SERVICE" -> result.putAll(row("script_id", project.script.id, "script_version_id", project.script.versionId));
            case "DEPLOY", "ROLLBACK" -> result.putAll(row("target_id", project.target,
                    "build_script_version_id", project.script.versionId, "start_script_version_id", project.otherScript.versionId,
                    "config_version_id", project.config.versionId));
            case "HEALTH_CHECK" -> result.put("target_id", project.target);
            case "CLEANUP" -> result.put("cleanup_plan_id", project.plan);
            default -> { }
        }
        return result;
    }

    private Map<String, Object> serviceRow(long project, Long target, long job) {
        long id = nextId();
        return row("id", id, "project_id", project, "target_id", target, "job_id", job, "runner_id", runner,
                "execution_token", "execution-" + id, "run_as", "apphub-runner");
    }

    private Map<String, Object> releaseRow(Project project, long target) {
        long id = nextId();
        return row("id", id, "project_id", project.id, "target_id", target, "version_label", "v" + id,
                "source_revision", "revision-" + id, "artifact_digest", DIGEST, "storage_key", "releases/" + id,
                "build_script_version_id", project.script.versionId, "start_script_version_id", project.otherScript.versionId,
                "config_version_id", project.config.versionId, "created_at", CREATED);
    }

    private Graph graph(Project project, long target) {
        long job = insert("execution_jobs", changed(job(project, "DEPLOY"), "target_id", target));
        long service = insert("service_instances", serviceRow(project.id, target, job));
        long release = insert("releases", releaseRow(project, target));
        return new Graph(target, job, service, release);
    }

    private Map<String, Object> deploymentRow(Project project, Graph graph) {
        return row("id", nextId(), "project_id", project.id, "target_id", graph.target, "job_id", graph.job,
                "service_instance_id", graph.service, "release_id", graph.release, "config_version_id", project.config.versionId,
                "operation", "DEPLOY", "requested_by", user, "created_at", CREATED);
    }

    private void rejectJobCheck(String type, String column, Object value, String constraintSuffix) {
        // CLEANUP needs a distinct, unconsumed plan so a duplicate key cannot mask the CHECK under test.
        Map<String, Object> candidate = job(a, type);
        if (type.equals("CLEANUP")) {
            candidate.put("cleanup_plan_id", insert("cleanup_plans", planRow(a.id)));
        }
        candidate.put(column, value);
        check("ck_execution_jobs_" + constraintSuffix, () -> insert("execution_jobs", candidate));
    }

    private long nextId() {
        return ++sequence;
    }

    private String digest() {
        return String.format("%064x", nextId());
    }

    private static Map<String, Object> row(Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) {
            result.put((String) entries[i], entries[i + 1]);
        }
        return result;
    }

    private static Map<String, Object> changed(Map<String, Object> source, Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        result.putAll(row(entries));
        return result;
    }

    private static String insertSql(String table, Map<String, Object> values) {
        return "INSERT INTO " + table + " (" + String.join(",", values.keySet()) + ") VALUES ("
                + String.join(",", Collections.nCopies(values.size(), "?")) + ")";
    }

    private long insert(String table, Map<String, Object> values) {
        assertThat(jdbc.update(insertSql(table, values), values.values().toArray())).isEqualTo(1);
        return values.containsKey("id") ? ((Number) values.get("id")).longValue() : 0;
    }

    private static void insert(Connection connection, String table, Map<String, Object> values) throws SQLException {
        assertThat(update(connection, insertSql(table, values), values.values().toArray())).isEqualTo(1);
    }

    private static int update(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(10);
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            return statement.executeUpdate();
        }
    }

    private static int cas(Connection connection, Family family, long identity, long head, long baseVersion) throws SQLException {
        return update(connection, "UPDATE " + family.headTable
                + " SET current_version_id = ?, version = version + 1 WHERE id = ? AND version = ?", head, identity, baseVersion);
    }

    private static long readHeadVersion(Connection connection, Family family, long identity) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT version FROM " + family.headTable + " WHERE id = ?")) {
            statement.setLong(1, identity);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private long count(String table, long id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE id = ?", Long.class, id);
    }

    private void assertHead(Family family, long identity, long head, long version) {
        assertThat(jdbc.queryForMap("SELECT current_version_id, version FROM " + family.headTable + " WHERE id = ?", identity))
                .containsEntry("current_version_id", head).containsEntry("version", version);
    }

    private static void check(String constraint, Runnable action) {
        mysqlError(3819, "HY000", constraint, action);
    }

    private static void foreignKey(String constraint, Runnable action) {
        mysqlError(1452, "23000", constraint, action);
    }

    private static void restricted(String constraint, Runnable action) {
        mysqlError(1451, "23000", constraint, action);
    }

    private static void duplicate(String constraint, Runnable action) {
        mysqlError(1062, "23000", constraint, action);
    }

    private static void immutable(Runnable action) {
        mysqlError(1644, "45000", "cannot be changed", action);
    }

    private static void mysqlError(int code, String state, String constraintOrMessage, Runnable action) {
        DataAccessException failure = assertThrows(DataAccessException.class, action::run, constraintOrMessage);
        assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class, sql -> {
            assertThat(sql.getErrorCode()).as(constraintOrMessage).isEqualTo(code);
            assertThat(sql.getSQLState()).as(constraintOrMessage).isEqualTo(state);
            assertThat(sql.getMessage()).contains(constraintOrMessage);
        });
    }

    /**
     * A row can violate several constraints at once and MySQL reports an arbitrary one of them, so assert
     * both the error class and that a genuinely applicable constraint is named.
     */
    private static void foreignKeyOr(Runnable action, String... constraints) {
        mysqlAnyError(1452, "23000", constraints, action);
    }

    private static void checkOr(Runnable action, String... constraints) {
        mysqlAnyError(3819, "HY000", constraints, action);
    }

    private static void mysqlAnyError(int code, String state, String[] constraints, Runnable action) {
        DataAccessException failure = assertThrows(DataAccessException.class, action::run, constraints[0]);
        assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class, sql -> {
            assertThat(sql.getErrorCode()).as(String.join("/", constraints)).isEqualTo(code);
            assertThat(sql.getSQLState()).as(String.join("/", constraints)).isEqualTo(state);
            assertThat(sql.getMessage()).containsAnyOf(constraints);
        });
    }

    private enum Family {
        SCRIPT("project_scripts", "script_versions", "script"),
        CONFIG("project_configs", "config_versions", "config"),
        SECRET("project_secrets", "secret_versions", "secret");

        final String headTable;
        final String versionTable;
        final String identity;

        Family(String headTable, String versionTable, String identity) {
            this.headTable = headTable;
            this.versionTable = versionTable;
            this.identity = identity;
        }
    }

    private record Resource(long id, long versionId) { }

    private record Graph(long target, long job, long service, long release) { }

    private record Project(long root, long id, Resource script, Resource otherScript, Resource config,
                           Resource otherConfig, Resource secret, Resource otherSecret, long target, long otherTarget, long plan) {
        Resource resource(Family family) {
            return switch (family) {
                case SCRIPT -> script;
                case CONFIG -> config;
                case SECRET -> secret;
            };
        }

        Resource sibling(Family family) {
            return switch (family) {
                case SCRIPT -> otherScript;
                case CONFIG -> otherConfig;
                case SECRET -> otherSecret;
            };
        }
    }
}
