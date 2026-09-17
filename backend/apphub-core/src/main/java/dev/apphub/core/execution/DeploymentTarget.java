package dev.apphub.core.execution;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * One deployable environment per project. It pins immutable build/start script versions instead of storing
 * mutable commands, and holds the single active release/job pointers for that target.
 */
@Entity
@Table(name = "deployment_targets")
public class DeploymentTarget {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    @Pattern(regexp = "DEVELOPMENT|STAGING|PRODUCTION")
    @Column(name = "environment", nullable = false, length = 16, updatable = false)
    private String environment;

    @Pattern(regexp = "LOCAL_PROCESS|CONTAINER")
    @Column(name = "driver", nullable = false, length = 16)
    private String driver;

    @Column(name = "build_script_version_id", nullable = false)
    private Long buildScriptVersionId;

    @Column(name = "start_script_version_id", nullable = false)
    private Long startScriptVersionId;

    @NotBlank
    @Size(max = 1024)
    @Column(name = "artifact_path", nullable = false, length = 1024)
    private String artifactPath;

    @Min(1)
    @Max(65535)
    @Column(name = "port", nullable = false)
    private int port;

    @NotBlank
    @Size(max = 1024)
    @Column(name = "health_path", nullable = false, length = 1024)
    private String healthPath;

    @Min(1)
    @Max(300)
    @Column(name = "health_timeout_seconds", nullable = false)
    private int healthTimeoutSeconds;

    @Column(name = "active_release_id")
    private Long activeReleaseId;

    @Column(name = "active_job_id")
    private Long activeJobId;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    protected DeploymentTarget() {
    }

    public DeploymentTarget(Long projectId, String environment, String driver, Long buildScriptVersionId,
                            Long startScriptVersionId, String artifactPath, int port, String healthPath,
                            int healthTimeoutSeconds) {
        this.projectId = projectId;
        this.environment = environment;
        this.driver = driver;
        this.buildScriptVersionId = buildScriptVersionId;
        this.startScriptVersionId = startScriptVersionId;
        this.artifactPath = artifactPath;
        this.port = port;
        this.healthPath = healthPath;
        this.healthTimeoutSeconds = healthTimeoutSeconds;
    }

    public Long getId() {
        return id;
    }

    public Long getProjectId() {
        return projectId;
    }

    public String getEnvironment() {
        return environment;
    }

    public String getDriver() {
        return driver;
    }

    public Long getBuildScriptVersionId() {
        return buildScriptVersionId;
    }

    public Long getStartScriptVersionId() {
        return startScriptVersionId;
    }

    public String getArtifactPath() {
        return artifactPath;
    }

    public int getPort() {
        return port;
    }

    public String getHealthPath() {
        return healthPath;
    }

    public int getHealthTimeoutSeconds() {
        return healthTimeoutSeconds;
    }

    public Long getActiveReleaseId() {
        return activeReleaseId;
    }

    public Long getActiveJobId() {
        return activeJobId;
    }

    public Long getVersion() {
        return version;
    }

    public void setDriver(String driver) {
        this.driver = driver;
    }

    public void setBuildScriptVersionId(Long buildScriptVersionId) {
        this.buildScriptVersionId = buildScriptVersionId;
    }

    public void setStartScriptVersionId(Long startScriptVersionId) {
        this.startScriptVersionId = startScriptVersionId;
    }

    public void setArtifactPath(String artifactPath) {
        this.artifactPath = artifactPath;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public void setHealthPath(String healthPath) {
        this.healthPath = healthPath;
    }

    public void setHealthTimeoutSeconds(int healthTimeoutSeconds) {
        this.healthTimeoutSeconds = healthTimeoutSeconds;
    }
}
