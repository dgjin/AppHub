package dev.apphub.core.project;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Discovery is display metadata for the registry: bounded, symlink-free and never inventing a value. */
class ProjectDirectoryScannerTest {
    private final ProjectDirectoryScanner scanner = new ProjectDirectoryScanner(new ObjectMapper());

    @Test
    void aNodeApplicationIsReportedWithItsManifestMetadataAndScriptCandidates(@TempDir Path root) throws IOException {
        write(root.resolve("web-app/package.json"), """
                {"name": "web-app", "version": "2.3.4", "description": "Demo web application",
                 "dependencies": {"react": "^19.0.0", "react-dom": "^19.0.0"},
                 "scripts": {"build": "vite build", "dev": "vite"}}
                """);

        ProjectDirectoryScanner.ScanResult result = scanner.scan(root);

        assertThat(result.truncated()).isFalse();
        assertThat(result.directoriesVisited()).isPositive();
        assertThat(result.projects()).singleElement().satisfies(project -> {
            assertThat(project.relativePath()).isEqualTo("web-app");
            assertThat(project.name()).isEqualTo("web-app");
            assertThat(project.ecosystem()).isEqualTo("NODE");
            assertThat(project.framework()).isEqualTo("React");
            assertThat(project.description()).isEqualTo("Demo web application");
            assertThat(project.detectedVersion()).isEqualTo("2.3.4");
            assertThat(project.gitBranch()).isNull();
            assertThat(project.candidateScripts()).containsExactly("npm run build", "npm run dev");
        });
    }

    @Test
    void theRootItselfIsReportedAsDotAndStillYieldsItsChildApplications(@TempDir Path root) throws IOException {
        write(root.resolve("package.json"), "{\"name\": \"root-app\", \"version\": \"9.9.9\"}");
        write(root.resolve("child-app/package.json"), "{\"name\": \"child-app\"}");

        ProjectDirectoryScanner.ScanResult result = scanner.scan(root);

        Map<String, ProjectDirectoryScanner.DiscoveredProject> byPath = byPath(result);
        assertThat(byPath).containsOnlyKeys(".", "child-app");
        assertThat(byPath.get(".").name()).isEqualTo(root.getFileName().toString());
        assertThat(byPath.get(".").detectedVersion()).isEqualTo("9.9.9");
        assertThat(byPath.get("child-app").ecosystem()).isEqualTo("NODE");
    }

    @Test
    void dependencyAndBuildDirectoriesAreNeverProjectsOfTheirOwn(@TempDir Path root) throws IOException {
        // Inside a candidate the walk stops, so nothing under an application can leak in as a project.
        write(root.resolve("app/package.json"), "{\"name\": \"app\"}");
        write(root.resolve("app/node_modules/dep/package.json"), "{\"name\": \"dep\"}");
        write(root.resolve("app/dist/index.html"), "<html></html>");
        // Under a plain directory the pruned names are skipped, but a real application is still found.
        write(root.resolve("parent/node_modules/dep/package.json"), "{\"name\": \"dep\"}");
        write(root.resolve("parent/dist/index.html"), "<html></html>");
        write(root.resolve("parent/build/package.json"), "{\"name\": \"built\"}");
        write(root.resolve("parent/inner-app/package.json"), "{\"name\": \"inner-app\"}");

        ProjectDirectoryScanner.ScanResult result = scanner.scan(root);

        assertThat(byPath(result)).containsOnlyKeys("app", "parent/inner-app");
    }

    @Test
    void eachMarkerFamilyMapsToItsOwnEcosystem(@TempDir Path root) throws IOException {
        write(root.resolve("py-req/requirements.txt"), "fastapi==0.115\nuvicorn\n");
        write(root.resolve("py-req/main.py"), "print('hi')\n");
        write(root.resolve("py-loose/helper.py"), "print('hi')\n");
        write(root.resolve("go-app/go.mod"), "module example.com/app\n");
        write(root.resolve("rust-app/Cargo.toml"), "[package]\nversion = \"0.3.1\"\n");
        write(root.resolve("java-app/pom.xml"), "<project></project>");
        write(root.resolve("gradle-app/build.gradle"), "plugins {}\n");
        write(root.resolve("docker-app/docker-compose.yml"), "services: {}\n");
        Files.createDirectories(root.resolve("ios-app/Thing.xcodeproj"));
        write(root.resolve("static-app/index.html"), "<html></html>");
        Files.createDirectories(root.resolve("repo-only/.git"));

        Map<String, ProjectDirectoryScanner.DiscoveredProject> byPath = byPath(scanner.scan(root));

        assertThat(byPath.keySet()).containsExactlyInAnyOrder("py-req", "py-loose", "go-app", "rust-app", "java-app",
                "gradle-app", "docker-app", "ios-app", "static-app", "repo-only");
        assertThat(byPath.get("py-req").ecosystem()).isEqualTo("PYTHON");
        assertThat(byPath.get("py-req").framework()).isEqualTo("FastAPI");
        assertThat(byPath.get("py-req").candidateScripts()).containsExactly("python main.py",
                "pip install -r requirements.txt");
        assertThat(byPath.get("py-loose").ecosystem()).isEqualTo("PYTHON");
        assertThat(byPath.get("py-loose").framework()).isEqualTo("Python");
        assertThat(byPath.get("go-app").ecosystem()).isEqualTo("GO");
        assertThat(byPath.get("go-app").framework()).isEqualTo("Go");
        assertThat(byPath.get("rust-app").ecosystem()).isEqualTo("RUST");
        assertThat(byPath.get("rust-app").detectedVersion()).isEqualTo("0.3.1");
        assertThat(byPath.get("java-app").ecosystem()).isEqualTo("JAVA");
        assertThat(byPath.get("java-app").framework()).isEqualTo("Maven");
        assertThat(byPath.get("gradle-app").framework()).isEqualTo("Gradle");
        assertThat(byPath.get("docker-app").ecosystem()).isEqualTo("OTHER");
        assertThat(byPath.get("docker-app").framework()).isEqualTo("Docker");
        assertThat(byPath.get("ios-app").ecosystem()).isEqualTo("OTHER");
        assertThat(byPath.get("ios-app").framework()).isEqualTo("Xcode");
        assertThat(byPath.get("static-app").ecosystem()).isEqualTo("OTHER");
        assertThat(byPath.get("static-app").framework()).isEqualTo("Static HTML");
        assertThat(byPath.get("repo-only").ecosystem()).isEqualTo("UNKNOWN");
        assertThat(byPath.get("repo-only").framework()).isNull();
    }

    @Test
    void composeProjectsAreRegisteredButNeverYieldComposeCommands(@TempDir Path root) throws IOException {
        // ADR-07 keeps compose a controlled script an admin registers explicitly, so discovery
        // registers the application without proposing any compose command.
        write(root.resolve("stack/compose.yaml"), "services: {}\n");
        write(root.resolve("legacy/docker-compose.yml"), "services: {}\n");
        write(root.resolve("image/Dockerfile"), "FROM scratch\n");

        Map<String, ProjectDirectoryScanner.DiscoveredProject> byPath = byPath(scanner.scan(root));

        assertThat(byPath).containsOnlyKeys("stack", "legacy", "image");
        assertThat(byPath.get("stack").framework()).isEqualTo("Docker");
        assertThat(byPath.get("stack").candidateScripts()).isEmpty();
        assertThat(byPath.get("legacy").framework()).isEqualTo("Docker");
        assertThat(byPath.get("legacy").candidateScripts()).isEmpty();
        assertThat(byPath.get("image").candidateScripts()).containsExactly("docker build -t app:latest .");
    }

    @Test
    void theWalkStopsAtTheConfiguredDepth(@TempDir Path root) throws IOException {
        write(root.resolve("a/b/c/package.json"), "{\"name\": \"deep-3\"}");
        write(root.resolve("x/y/z/w/package.json"), "{\"name\": \"deep-4\"}");

        ProjectDirectoryScanner.ScanResult result = scanner.scan(root);

        assertThat(byPath(result)).containsOnlyKeys("a/b/c");
    }

    @Test
    void theDirectoryBudgetTruncatesTheResultInsteadOfRunningAway(@TempDir Path root) throws IOException {
        write(root.resolve("aaa/package.json"), "{\"name\": \"aaa\"}");
        write(root.resolve("bbb/package.json"), "{\"name\": \"bbb\"}");
        write(root.resolve("ccc/package.json"), "{\"name\": \"ccc\"}");
        ProjectDirectoryScanner bounded = new ProjectDirectoryScanner(new ObjectMapper(), 3, 2);

        ProjectDirectoryScanner.ScanResult result = bounded.scan(root);

        assertThat(result.truncated()).isTrue();
        assertThat(result.directoriesVisited()).isEqualTo(2);
        assertThat(byPath(result)).containsOnlyKeys("aaa", "bbb");
    }

    @Test
    void anUnreadableDirectoryNeverFailsTheScan(@TempDir Path root) throws IOException {
        write(root.resolve("locked/package.json"), "{\"name\": \"locked\"}");
        Path locked = root.resolve("locked");
        Set<java.nio.file.attribute.PosixFilePermission> original = Files.getPosixFilePermissions(locked);
        Files.setPosixFilePermissions(locked, Set.of());
        try {
            Assumptions.assumeFalse(Files.isReadable(locked), "chmod 000 has no effect for this user");
            write(root.resolve("after/package.json"), "{\"name\": \"after\"}");

            ProjectDirectoryScanner.ScanResult result = scanner.scan(root);

            // The locked application is skipped exactly like an empty directory, and the scan still ends.
            assertThat(byPath(result)).containsOnlyKeys("after");
        } finally {
            Files.setPosixFilePermissions(locked, original);
        }
    }

    @Test
    void aVersionFileOutranksManifestMetadataAndTheGitHeadNamesTheBranch(@TempDir Path root) throws IOException {
        write(root.resolve("app/package.json"), "{\"name\": \"app\", \"version\": \"1.0.0\"}");
        write(root.resolve("app/VERSION"), "v2.5.0\n");
        write(root.resolve("app/.git/HEAD"), "ref: refs/heads/feature-x\n");

        Map<String, ProjectDirectoryScanner.DiscoveredProject> byPath = byPath(scanner.scan(root));

        assertThat(byPath.get("app").detectedVersion()).isEqualTo("2.5.0");
        assertThat(byPath.get("app").gitBranch()).isEqualTo("feature-x");
    }

    @Test
    void anUnparseableManifestStillYieldsANodeApplication(@TempDir Path root) throws IOException {
        write(root.resolve("broken/package.json"), "{ this is not json");

        ProjectDirectoryScanner.ScanResult result = scanner.scan(root);

        assertThat(result.projects()).singleElement().satisfies(project -> {
            assertThat(project.ecosystem()).isEqualTo("NODE");
            assertThat(project.framework()).isNull();
            assertThat(project.description()).isEmpty();
            assertThat(project.candidateScripts()).isEmpty();
        });
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static Map<String, ProjectDirectoryScanner.DiscoveredProject> byPath(
            ProjectDirectoryScanner.ScanResult result) {
        return result.projects().stream().collect(Collectors.toMap(
                ProjectDirectoryScanner.DiscoveredProject::relativePath, Function.identity()));
    }
}
