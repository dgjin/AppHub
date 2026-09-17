package dev.apphub.core.execution;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/** A runner process identity that outlives PID reuse; leases reference identity_key rather than a PID. */
@Entity
@Table(name = "runner_instances")
public class RunnerInstance {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @NotBlank
    @Size(max = 128)
    @Column(name = "identity_key", nullable = false, unique = true, length = 128)
    private String identityKey;

    @PositiveOrZero
    @Column(name = "generation", nullable = false)
    private long generation;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "started_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant startedAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "heartbeat_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant heartbeatAt;

    @Pattern(regexp = "STARTING|RUNNING|STOPPING|STOPPED|FAILED|UNKNOWN")
    @Column(name = "status", nullable = false, length = 16)
    private String status;

    protected RunnerInstance() {
    }

    public RunnerInstance(String identityKey, Instant startedAt, String status) {
        this.identityKey = identityKey;
        this.startedAt = startedAt;
        this.heartbeatAt = startedAt;
        this.status = status;
    }

    public Long getId() {
        return id;
    }

    public String getIdentityKey() {
        return identityKey;
    }

    public long getGeneration() {
        return generation;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getHeartbeatAt() {
        return heartbeatAt;
    }

    public String getStatus() {
        return status;
    }

    public void heartbeat(Instant at, String status) {
        this.heartbeatAt = at;
        this.status = status;
    }
}
