package dev.apphub.runner.execution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The plan is built only from the frozen payload, and its working directory stays inside the project. */
class JobExecutionPlanTest {
    @TempDir
    Path project;

    @Test
    void buildsTheExactArgvWithAnEnvironmentThatNeverInherits() throws IOException {
        Files.createDirectories(project.resolve("src"));

        JobExecutionPlan.Result result = JobExecutionPlan.of(
                new JobExecutionPlan.Payload("/bin/echo", List.of("--profile", "prod; rm -rf /"), "src", 60,
                        Map.of("PROFILE", "prod")),
                project, Map.of("PATH", "/usr/bin:/bin", "BASELINE", "yes"));

        assertThat(result.usable()).isTrue();
        JobExecutionPlan plan = result.plan();
        assertThat(plan.command()).containsExactly("/bin/echo", "--profile", "prod; rm -rf /");
        assertThat(plan.workingDirectory()).isEqualTo(project.resolve("src").toRealPath());
        assertThat(plan.timeout()).hasSeconds(60);
        assertThat(plan.environment()).containsEntry("BASELINE", "yes").containsEntry("PROFILE", "prod");
        assertThat(plan.environment()).doesNotContainKeys("HOME", "USER", "SHELL");
    }

    @Test
    void aPayloadCannotEscapeTheProjectDirectory() throws IOException {
        Path outside = Files.createDirectories(project.getParent().resolve("outside-plan"));
        assertThat(JobExecutionPlan.of(new JobExecutionPlan.Payload("/bin/echo", List.of(), "../../outside-plan", 60,
                Map.of()), project, Map.of()).failureCode()).isEqualTo("WORKING_DIRECTORY_OUTSIDE_PROJECT");
        // An absolute cwd is normalised against the project and therefore also refused.
        assertThat(JobExecutionPlan.of(new JobExecutionPlan.Payload("/bin/echo", List.of(), outside.toString(), 60,
                Map.of()), project, Map.of()).failureCode()).isEqualTo("WORKING_DIRECTORY_OUTSIDE_PROJECT");
        assertThat(Files.exists(project.resolve("src"))).isFalse();
    }

    @Test
    void malformedPayloadsAreRefusedRatherThanGuessed() {
        assertThat(JobExecutionPlan.of(new JobExecutionPlan.Payload("  ", List.of(), ".", 60, Map.of()), project,
                Map.of()).failureCode()).isEqualTo("MISSING_EXECUTABLE");
        assertThat(JobExecutionPlan.of(new JobExecutionPlan.Payload("/bin/echo", List.of(), ".", 0, Map.of()), project,
                Map.of()).failureCode()).isEqualTo("INVALID_TIMEOUT");
        assertThat(JobExecutionPlan.of(new JobExecutionPlan.Payload("/bin/echo", List.of(), ".", 86_401, Map.of()),
                project, Map.of()).failureCode()).isEqualTo("INVALID_TIMEOUT");
        assertThat(JobExecutionPlan.of(new JobExecutionPlan.Payload("/bin/echo", java.util.Arrays.asList("ok", null),
                ".", 60, Map.of()), project, Map.of()).failureCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(JobExecutionPlan.of(new JobExecutionPlan.Payload("/bin/echo", List.of(), "absent-dir", 60,
                Map.of()), project, Map.of()).failureCode()).isEqualTo("WORKING_DIRECTORY_UNAVAILABLE");
    }
}
