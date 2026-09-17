package dev.apphub.api.operations;

import dev.apphub.api.execution.HealthProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The operations observation against real MySQL. One reading carries queue depth, expired leases,
 * frozen work, runner heartbeats, instance-health staleness, disk usage and backup age; a reading that
 * is no longer current reports unknown instead of carrying its last value forward; and a failed
 * database read never invents numbers - the last successful observation stays until it ages out while
 * apphub_db_up reports the truth of the latest attempt. A database that is slow to refuse is answered
 * from the last observation inside the bounded wait window, so the scrape itself survives the outage.
 */
@Testcontainers
class OperationsSnapshotMySqlTest {
    private static final String PAYLOAD = "{\"executable\":\"/bin/echo\",\"argv\":[\"queued\"],"
            + "\"cwdRelativePath\":\".\",\"timeoutSeconds\":60,\"versionNo\":1}";
    private static final Path ROOT = createDirectory("apphub-operations-root");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_operations_test")
            .withUsername("apphub_operations")
            .withPassword("isolated-operations-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    private JdbcTemplate jdbc;
    private SwitchableDataSource reads;
    private MutableClock clock;

    private static Path createDirectory(String prefix) {
        try {
            return Files.createTempDirectory(prefix).toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to prepare " + prefix, failure);
        }
    }

    @BeforeEach
    void setUp() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        DriverManagerDataSource live = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
        jdbc = new JdbcTemplate(live);
        reads = new SwitchableDataSource(live);
        clock = new MutableClock(Instant.now());
        seed();
    }

    @Test
    void oneObservationCarriesQueueLeaseRunnerAndHealthSignals() {
        OperationsSnapshotService snapshots = snapshots(60, 5, 5, "", List.of());

        var export = snapshots.export();

        assertThat(export.observedAt()).isEqualTo(clock.instant());
        assertThat(export.observationAgeSeconds()).isZero();
        assertThat(export.fresh()).isEqualTo(1.0);
        assertThat(export.databaseUp()).isEqualTo(1.0);
        assertThat(export.queuedJobs()).isEqualTo(2.0);
        assertThat(export.oldestQueuedAgeSeconds()).isBetween(85.0, 120.0);
        assertThat(export.expiredLeases()).isEqualTo(1.0);
        assertThat(export.frozenUnknownJobs()).isEqualTo(1.0);
        // Only STARTING/RUNNING rows are registered runners; the STOPPED one is neither counted nor listed.
        assertThat(export.registeredRunners()).isEqualTo(2.0);
        assertThat(export.runnerHeartbeatAgeSeconds()).containsOnlyKeys("runner-fresh", "runner-slow");
        assertThat(export.runnerHeartbeatAgeSeconds().get("runner-fresh")).isBetween(0.0, 30.0);
        assertThat(export.runnerHeartbeatAgeSeconds().get("runner-slow")).isBetween(35.0, 90.0);
        assertThat(export.maxRunnerHeartbeatAgeSeconds()).isBetween(35.0, 90.0);
        // Instance health mirrors the presentation rule: UNKNOWN, never checked, or checked longer ago
        // than the health staleness window counts; STOPPED instances and fresh UP evidence do not.
        assertThat(export.instancesWithUnknownHealth()).isEqualTo(2.0);
        // Nothing unconfigured is invented: no disk path and no backup directory both stay unknown.
        assertThat(export.diskUsedRatios()).isEmpty();
        assertThat(export.backupPresent()).isNaN();
        assertThat(export.backupAgeSeconds()).isNaN();
    }

    @Test
    void aStaleReadingGoesUnknownWhileDbUpReportsTheLatestAttempt() {
        OperationsSnapshotService snapshots = snapshots(60, 5, 5, "", List.of());
        List<Map<String, Double>> pushed = new ArrayList<>();
        snapshots.onRunnerHeartbeats((observedAt, ages) -> pushed.add(ages));

        var first = snapshots.export();
        assertThat(first.queuedJobs()).isEqualTo(2.0);
        assertThat(pushed).hasSize(1);
        assertThat(pushed.getLast().get("runner-slow")).isBetween(35.0, 90.0);

        // The database turns unreadable: the last successful reading stays and db_up tells the truth.
        reads.switchTo(new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:9/apphub_unreachable?connectTimeout=1000", "nobody", "nothing"));
        clock.advance(Duration.ofSeconds(30));
        var whileFresh = snapshots.export();
        assertThat(whileFresh.databaseUp()).isZero();
        assertThat(whileFresh.fresh()).isEqualTo(1.0);
        assertThat(whileFresh.queuedJobs()).isEqualTo(2.0);
        assertThat(whileFresh.observationAgeSeconds()).isEqualTo(30.0);

        // Past the staleness window the kept reading is no longer presented as a value: it reports NaN,
        // and so do the runner rows pushed to the registry.
        clock.advance(Duration.ofSeconds(40));
        var expired = snapshots.export();
        assertThat(expired.databaseUp()).isZero();
        assertThat(expired.fresh()).isZero();
        assertThat(expired.queuedJobs()).isNaN();
        assertThat(expired.maxRunnerHeartbeatAgeSeconds()).isNaN();
        assertThat(expired.observationAgeSeconds()).isEqualTo(70.0);
        assertThat(expired.runnerHeartbeatAgeSeconds()).containsOnlyKeys("runner-fresh", "runner-slow");
        assertThat(expired.runnerHeartbeatAgeSeconds().get("runner-slow")).isNaN();
        assertThat(pushed.getLast().get("runner-slow")).isNaN();

        // The database returns: the next observation is current again and the rows recover.
        reads.switchTo(new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        clock.advance(Duration.ofSeconds(5));
        var recovered = snapshots.export();
        assertThat(recovered.databaseUp()).isEqualTo(1.0);
        assertThat(recovered.fresh()).isEqualTo(1.0);
        assertThat(recovered.queuedJobs()).isEqualTo(2.0);
        assertThat(recovered.observationAgeSeconds()).isZero();
        assertThat(pushed.getLast().get("runner-slow")).isBetween(35.0, 90.0);
    }

    @Test
    void filesystemSignalsReportUnknownUntilTheyCanBeMeasured() throws IOException {
        Path missing = ROOT.resolve("not-measurable");
        var unmeasured = snapshots(60, 5, 5, "", List.of(missing.toString())).export();
        // The configured path stays in the export so its absence of a value is alertable, never dropped.
        assertThat(unmeasured.diskUsedRatios()).containsOnlyKeys(missing.toString());
        assertThat(unmeasured.diskUsedRatios().get(missing.toString())).isNaN();
        // An unconfigured backup directory is unknown, not "no backups".
        assertThat(unmeasured.backupPresent()).isNaN();
        assertThat(unmeasured.backupAgeSeconds()).isNaN();

        // A configured but empty backup directory is measured: present=0 is the truth the alert covers.
        Path backups = Files.createDirectories(ROOT.resolve("empty"));
        var empty = snapshots(60, 5, 5, backups.toString(), List.of(ROOT.toString())).export();
        assertThat(empty.backupPresent()).isZero();
        assertThat(empty.backupAgeSeconds()).isNaN();
        assertThat(empty.diskUsedRatios().get(ROOT.toString())).isBetween(0.0, 1.0);

        // A real backup file is measured by its age and the disk path by its used fraction.
        Path newest = Files.writeString(backups.resolve("apphub-backup.sql"), "backup");
        Files.setLastModifiedTime(newest, FileTime.from(clock.instant().minus(Duration.ofHours(2))));
        var measured = snapshots(60, 5, 5, backups.toString(), List.of(ROOT.toString())).export();
        assertThat(measured.backupPresent()).isEqualTo(1.0);
        assertThat(measured.backupAgeSeconds()).isBetween(7_100.0, 7_400.0);
        assertThat(measured.diskUsedRatios().get(ROOT.toString())).isBetween(0.0, 1.0);
    }

    @Test
    void aDatabaseSlowToRefuseNeverDragsAScrapePastItsWaitWindow() throws InterruptedException {
        try (OperationsSnapshotService snapshots = snapshots(60, 1, 2, "", List.of())) {
            var first = snapshots.export();
            assertThat(first.queuedJobs()).isEqualTo(2.0);
            assertThat(first.databaseUp()).isEqualTo(1.0);

            // The database stops refusing quickly: every acquisition now burns eight seconds before it
            // fails, the way a pool eats its whole connection timeout. The wait window is two seconds.
            reads.switchTo(new SlowRefusingDataSource(Duration.ofSeconds(8)));
            clock.advance(Duration.ofSeconds(2));

            long startedAt = System.nanoTime();
            var duringOutage = snapshots.export();
            long waitedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();

            // The scrape was answered inside its window from the last observation instead of being dragged
            // along by the slow read, so the signals that describe the outage survive it.
            assertThat(waitedMillis).isLessThan(6_000);
            assertThat(duringOutage.queuedJobs()).isEqualTo(2.0);
            assertThat(duringOutage.databaseUp()).isEqualTo(1.0);

            // When the slow attempt finally fails, db_up reports the truth; the readings keep their last
            // successful values and age under the usual rule.
            var refused = awaitDatabaseDown(snapshots);
            assertThat(refused.databaseUp()).isZero();
            assertThat(refused.fresh()).isEqualTo(1.0);
            assertThat(refused.queuedJobs()).isEqualTo(2.0);
            assertThat(refused.observationAgeSeconds()).isEqualTo(2.0);
        }
    }

    @Test
    void theManyReadingsOfOneScrapeShareTheOneWaitWindow() throws InterruptedException {
        try (OperationsSnapshotService snapshots = snapshots(60, 1, 2, "", List.of())) {
            assertThat(snapshots.export().databaseUp()).isEqualTo(1.0);

            // One scrape reads a dozen meters in a row and every reading re-enters the service; the
            // database below burns eight seconds per acquisition while the wait window is two. The
            // window belongs to the refresh attempt, so every reading of the scrape shares the same
            // remaining window - if each reading waited a fresh one instead, the endpoint would stack
            // a dozen windows and lose the scrape timeout this bound exists to protect.
            reads.switchTo(new SlowRefusingDataSource(Duration.ofSeconds(8)));
            clock.advance(Duration.ofSeconds(2));

            long startedAt = System.nanoTime();
            OperationsSnapshotService.Export last = null;
            for (int meter = 0; meter < 12; meter++) {
                last = snapshots.export();
            }
            long waitedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();

            assertThat(waitedMillis).isLessThan(4_000);
            assertThat(last.queuedJobs()).isEqualTo(2.0);
            assertThat(last.databaseUp()).isEqualTo(1.0);

            // The one attempt still lands on its own; db_up then tells its truth as usual.
            var refused = awaitDatabaseDown(snapshots);
            assertThat(refused.databaseUp()).isZero();
        }
    }

    /** Polls until the background attempt has landed; every read in between is answered, never blocked. */
    private static OperationsSnapshotService.Export awaitDatabaseDown(OperationsSnapshotService snapshots)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        OperationsSnapshotService.Export export = snapshots.export();
        while (export.databaseUp() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(100);
            export = snapshots.export();
        }
        return export;
    }

    private OperationsSnapshotService snapshots(int stalenessSeconds, int refreshSeconds, int refreshWaitSeconds,
            String backupDirectory, List<String> diskPaths) {
        return new OperationsSnapshotService(new JdbcTemplate(reads),
                new OperationsProperties(stalenessSeconds, refreshSeconds, refreshWaitSeconds, backupDirectory,
                        diskPaths),
                new HealthProperties(60), clock);
    }

    private void seed() {
        jdbc.update("DELETE FROM service_instances");
        jdbc.update("DELETE FROM execution_jobs");
        jdbc.update("DELETE FROM runner_instances");
        ensureFixtures();
        registerRunner(1, "runner-fresh", -120, -5, "RUNNING");
        registerRunner(2, "runner-slow", -240, -40, "RUNNING");
        registerRunner(3, "runner-stopped", -600, -20, "STOPPED");
        enqueue("QUEUED", "queued-old", -90, null, null);
        enqueue("QUEUED", "queued-new", -5, null, null);
        enqueue("RUNNING", "running-expired", -400, "runner-fresh", -30);
        enqueue("RUNNING", "running-live", -400, "runner-fresh", 300);
        long frozen = enqueue("UNKNOWN", "frozen", -1_000, null, null);
        enqueue("SUCCEEDED", "succeeded", -600, null, null);
        insertInstance(frozen, "instance-fresh", "RUNNING", "UP", -30);
        insertInstance(frozen, "instance-unknown", "RUNNING", "UNKNOWN", null);
        insertInstance(frozen, "instance-stale", "RUNNING", "UP", -200);
        insertInstance(frozen, "instance-stopped", "STOPPED", "UNKNOWN", null);
    }

    private void ensureFixtures() {
        if (!jdbc.queryForList("SELECT id FROM project_roots", Long.class).isEmpty()) {
            return;
        }
        jdbc.update("""
                INSERT INTO app_users (username, password_hash, display_name, global_role, created_at)
                VALUES ('requester', 'hash', 'Requester', 'USER', CURRENT_TIMESTAMP(6))
                """);
        long requester = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        jdbc.update("""
                INSERT INTO project_roots (id, name, canonical_path, path_hash, created_by)
                VALUES (1, 'Operations root', ?, SHA2(?, 256), ?)
                """, ROOT.toString(), ROOT.toString(), requester);
        jdbc.update("""
                INSERT INTO projects (id, root_id, name, relative_path, path_hash)
                VALUES (1, 1, 'Operations project', 'proj', SHA2('proj', 256))
                """);
        jdbc.update("""
                INSERT INTO project_scripts (project_id, name, display_name, enabled, archived, version)
                VALUES (1, 'queued-job', 'Queued job', b'0', b'0', 0)
                """);
        long scriptId = jdbc.queryForObject("SELECT id FROM project_scripts", Long.class);
        jdbc.update("""
                INSERT INTO script_versions (project_id, script_id, version_no, executable, args_template,
                    parameter_schema, cwd_relative_path, kind, sensitive_category, timeout_seconds, manifest_digest,
                    storage_key, created_by, created_at)
                VALUES (1, ?, 1, '/bin/echo', '[]', '{"type":"object","properties":{},"required":[],
                    "additionalProperties":false}', '.', 'COMMAND', 'GENERAL', 60, SHA2('m', 256), 'k', ?,
                    CURRENT_TIMESTAMP(6))
                """, scriptId, requester);
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions", Long.class);
        jdbc.update("UPDATE project_scripts SET current_version_id = ?, enabled = b'1', version = version + 1"
                + " WHERE id = ?", versionId, scriptId);
    }

    private void registerRunner(long id, String identity, int startedOffsetSeconds, int heartbeatOffsetSeconds,
            String status) {
        jdbc.update("""
                INSERT INTO runner_instances (id, identity_key, generation, started_at, heartbeat_at, status)
                VALUES (?, ?, 0, TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)),
                    TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)), ?)
                """, id, identity, startedOffsetSeconds, heartbeatOffsetSeconds, status);
    }

    private long enqueue(String status, String idempotencyKey, int createdOffsetSeconds, String leaseOwner,
            Integer leaseUntilOffsetSeconds) {
        long scriptId = jdbc.queryForObject("SELECT id FROM project_scripts", Long.class);
        long versionId = jdbc.queryForObject("SELECT id FROM script_versions", Long.class);
        long requester = jdbc.queryForObject("SELECT id FROM app_users WHERE username = 'requester'", Long.class);
        jdbc.update("""
                INSERT INTO execution_jobs (project_id, root_id, script_id, script_version_id, type, status, payload,
                    requested_by, idempotency_scope, idempotency_key, request_hash, lease_owner, lease_until,
                    trace_id, created_at)
                VALUES (1, 1, ?, ?, 'COMMAND', ?, ?, ?, 'project:1', ?, SHA2(?, 256), ?,
                    TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)), 'trace-operations',
                    TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)))
                """, scriptId, versionId, status, PAYLOAD, requester, idempotencyKey, idempotencyKey, leaseOwner,
                leaseUntilOffsetSeconds, createdOffsetSeconds);
        return jdbc.queryForObject("SELECT MAX(id) FROM execution_jobs", Long.class);
    }

    private void insertInstance(long jobId, String token, String status, String healthStatus,
            Integer checkedOffsetSeconds) {
        jdbc.update("""
                INSERT INTO service_instances (project_id, job_id, runner_id, execution_token, run_as,
                    desired_state, status, health_status, health_checked_at)
                VALUES (1, ?, 1, ?, 'apphub-runner', 'RUNNING', ?, ?,
                    TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)))
                """, jobId, token, status, healthStatus, checkedOffsetSeconds);
    }

    /** Flips every read between the real database and a closed port without touching the live pool. */
    private static final class SwitchableDataSource extends AbstractDataSource {
        private volatile DataSource delegate;

        SwitchableDataSource(DataSource delegate) {
            this.delegate = delegate;
        }

        void switchTo(DataSource next) {
            this.delegate = next;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return delegate.getConnection();
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return delegate.getConnection(username, password);
        }
    }

    /** Every acquisition blocks far past any scrape before refusing: a database slow to say no. */
    private static final class SlowRefusingDataSource extends AbstractDataSource {
        private final Duration delay;

        SlowRefusingDataSource(Duration delay) {
            this.delay = delay;
        }

        @Override
        public Connection getConnection() throws SQLException {
            try {
                Thread.sleep(delay.toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            throw new SQLException("The database took " + delay + " to refuse the connection.");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return getConnection();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
