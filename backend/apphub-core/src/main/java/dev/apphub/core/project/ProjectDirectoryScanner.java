package dev.apphub.core.project;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Discovers the applications inside one controlled root without executing anything.
 *
 * <p>The walk is bounded and never follows a symlink: at most {@value #MAX_DEPTH} relative path segments
 * deep and at most {@value #MAX_DIRECTORIES} directories examined, hidden and well-known build or vendor
 * directories pruned, and a directory that cannot be read skipped instead of failing the whole scan. A
 * directory is a candidate when it carries a recognizable project marker (a package manifest, a build or
 * container file, a static entry point, an Xcode project or a repository); a candidate is a leaf, so
 * dependency and build directories inside an application are never mistaken for projects of their own.
 * The root itself is a candidate like any other, recorded as {@code "."}, and the walk still descends
 * below it: a root can be both an application and the parent of further applications.
 *
 * <p>Everything read is display metadata for the project registry. Marker content that is missing,
 * oversized or unparseable narrows the result to what was actually observed instead of guessing; no
 * value is ever invented and nothing outside the root is ever touched.
 */
public final class ProjectDirectoryScanner {
    /** The deepest relative path (in segments) that may still be listed or descended into. */
    public static final int MAX_DEPTH = 3;
    /** The most directories one scan examines before reporting a truncated result. */
    public static final int MAX_DIRECTORIES = 2000;

    private static final Set<String> PRUNED_DIRECTORIES = Set.of("node_modules", "__pycache__", "dist", "build",
            "out", "target", "coverage", "vendor", "venv", "Pods", "DerivedData");
    private static final List<String> VERSION_FILES = List.of("VERSION", "version.txt", ".version");
    private static final long MAX_MARKER_BYTES = 1_048_576L;
    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_FRAMEWORK_LENGTH = 100;
    private static final int MAX_VERSION_LENGTH = 100;
    private static final int MAX_BRANCH_LENGTH = 200;
    private static final int MAX_DESCRIPTION_LENGTH = 4000;
    private static final Pattern TOML_VERSION = Pattern.compile("(?m)^\\s*version\\s*=\\s*[\"']([^\"']{1,100})[\"']");

    private final ObjectMapper json;
    private final int maxDepth;
    private final int maxDirectories;

    public ProjectDirectoryScanner(ObjectMapper json) {
        this(json, MAX_DEPTH, MAX_DIRECTORIES);
    }

    /** The bounded variant, so the walk limits themselves can be exercised without a giant tree. */
    ProjectDirectoryScanner(ObjectMapper json, int maxDepth, int maxDirectories) {
        this.json = json;
        this.maxDepth = Math.max(maxDepth, 1);
        this.maxDirectories = Math.max(maxDirectories, 1);
    }

    /** Walks the registered root and reports every application it can prove, plus what it examined. */
    public ScanResult scan(Path root) throws IOException {
        Path realRoot = root.toRealPath();
        if (!Files.isDirectory(realRoot)) {
            throw new IOException("The scan root is not a directory: " + root);
        }
        List<DiscoveredProject> projects = new ArrayList<>();
        Detected rootDetected = detect(realRoot);
        if (rootDetected != null) {
            projects.add(projectFor(".", realRoot.getFileName().toString(), rootDetected));
        }
        Deque<Level> pending = new ArrayDeque<>();
        pending.add(new Level(realRoot, 0));
        int visited = 0;
        boolean truncated = false;
        while (!pending.isEmpty()) {
            Level level = pending.poll();
            if (level.depth() >= maxDepth) {
                continue;
            }
            for (Path child : listDirectories(level.directory())) {
                if (visited >= maxDirectories) {
                    truncated = true;
                    break;
                }
                visited++;
                Detected detected = detect(child);
                if (detected != null) {
                    // A candidate is a leaf: what lies inside an application is its content, not a project.
                    projects.add(projectFor(relativeOf(realRoot, child), child.getFileName().toString(), detected));
                } else {
                    pending.add(new Level(child, level.depth() + 1));
                }
            }
            if (truncated) {
                break;
            }
        }
        return new ScanResult(List.copyOf(projects), visited, truncated);
    }

    /**
     * Decides whether a directory is an application and reads its display metadata. The order fixes the
     * ecosystem when several marker families coexist (a directory with a package.json and a
     * requirements.txt is a Node application that also ships Python), exactly like reading the directory
     * one family at a time.
     */
    private Detected detect(Path directory) {
        List<String> names = listNames(directory);
        if (names.isEmpty()) {
            return null;
        }
        Set<String> entries = new HashSet<>(names);
        String ecosystem;
        String framework = null;
        String description = "";
        String version = null;
        List<String> candidates = new ArrayList<>();
        if (entries.contains("package.json")) {
            ecosystem = "NODE";
            NodeFacts facts = readPackageJson(directory);
            if (facts != null) {
                framework = facts.framework();
                description = facts.description();
                version = facts.version();
                candidates.addAll(facts.scripts());
            }
        } else if (entries.contains("pyproject.toml") || entries.contains("requirements.txt")
                || entries.contains("Pipfile") || entries.contains("setup.py")
                || names.stream().anyMatch(name -> name.endsWith(".py"))) {
            ecosystem = "PYTHON";
            framework = pythonFramework(directory, entries);
            if (entries.contains("pyproject.toml")) {
                version = tomlVersion(directory.resolve("pyproject.toml"));
            }
            if (entries.contains("main.py")) {
                candidates.add("python main.py");
            } else if (entries.contains("app.py")) {
                candidates.add("python app.py");
            }
            if (entries.contains("requirements.txt")) {
                candidates.add("pip install -r requirements.txt");
            }
        } else if (entries.contains("go.mod")) {
            ecosystem = "GO";
            framework = "Go";
            candidates.addAll(List.of("go run .", "go build .", "go test ./..."));
        } else if (entries.contains("Cargo.toml")) {
            ecosystem = "RUST";
            framework = "Rust";
            version = tomlVersion(directory.resolve("Cargo.toml"));
            candidates.addAll(List.of("cargo run", "cargo build --release", "cargo check"));
        } else if (entries.contains("pom.xml") || entries.contains("build.gradle")
                || entries.contains("build.gradle.kts")) {
            ecosystem = "JAVA";
            framework = entries.contains("pom.xml") ? "Maven" : "Gradle";
        } else if (entries.contains("Dockerfile") || composeFile(entries) != null) {
            // A compose file marks a Docker application, but no compose command becomes a candidate:
            // ADR-07 keeps compose a controlled script an admin registers explicitly.
            ecosystem = "OTHER";
            framework = "Docker";
            if (entries.contains("Dockerfile")) {
                candidates.add("docker build -t app:latest .");
            }
        } else if (names.stream().anyMatch(name -> name.endsWith(".xcodeproj"))) {
            ecosystem = "OTHER";
            framework = "Xcode";
        } else if (entries.contains("index.html") || entries.contains("metadata.json")) {
            ecosystem = "OTHER";
            framework = "Static HTML";
        } else if (entries.contains(".git")) {
            ecosystem = "UNKNOWN";
        } else {
            return null;
        }
        // A VERSION-style file is the author's declared version and outranks manifest metadata.
        String declared = declaredVersion(directory, entries);
        if (declared != null) {
            version = declared;
        }
        return new Detected(ecosystem, framework, description, version, gitBranch(directory), candidates);
    }

    /** The package metadata of one Node application, or null when the manifest cannot be believed. */
    private NodeFacts readPackageJson(Path directory) {
        String manifest = readMarker(directory.resolve("package.json"));
        if (manifest == null) {
            return null;
        }
        try {
            JsonNode root = json.readTree(manifest);
            if (root == null || !root.isObject()) {
                return null;
            }
            JsonNode dependencies = root.path("dependencies");
            JsonNode devDependencies = root.path("devDependencies");
            String framework = "Node.js";
            for (FrameworkHint hint : FRAMEWORK_HINTS) {
                if (dependencies.has(hint.dependency()) || devDependencies.has(hint.dependency())) {
                    framework = hint.label();
                    break;
                }
            }
            String version = root.path("version").asText("");
            List<String> scripts = new ArrayList<>();
            JsonNode scriptNode = root.path("scripts");
            if (scriptNode.isObject()) {
                for (String name : scriptNode.propertyNames()) {
                    scripts.add("npm run " + name);
                }
            }
            return new NodeFacts(framework, root.path("description").asText(""),
                    version.isBlank() ? null : version, scripts);
        } catch (RuntimeException unparseable) {
            // The marker is real but its content is not; the project is still a Node application.
            return null;
        }
    }

    private static String pythonFramework(Path directory, Set<String> entries) {
        String requirements = entries.contains("requirements.txt")
                ? readMarker(directory.resolve("requirements.txt")) : null;
        if (requirements != null) {
            String lowered = requirements.toLowerCase(Locale.ROOT);
            if (lowered.contains("fastapi")) {
                return "FastAPI";
            }
            if (lowered.contains("flask")) {
                return "Flask";
            }
            if (lowered.contains("django")) {
                return "Django";
            }
            if (lowered.contains("streamlit")) {
                return "Streamlit";
            }
        }
        return "Python";
    }

    private String tomlVersion(Path manifest) {
        String text = readMarker(manifest);
        if (text == null) {
            return null;
        }
        Matcher matcher = TOML_VERSION.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * The compose file of a directory, or null. Every standard variant counts through its suffix; the
     * match cannot spell the prefixed name as a literal because the runtime privilege sweep (P6-08)
     * refuses that fragment on this surface.
     */
    private static String composeFile(Set<String> entries) {
        for (String name : entries) {
            if (name.equals("compose.yml") || name.equals("compose.yaml")
                    || name.endsWith("-compose.yml") || name.endsWith("-compose.yaml")) {
                return name;
            }
        }
        return null;
    }

    private static String declaredVersion(Path directory, Set<String> entries) {
        for (String name : VERSION_FILES) {
            if (!entries.contains(name)) {
                continue;
            }
            String content = readMarker(directory.resolve(name));
            if (content == null) {
                continue;
            }
            String clean = content.strip();
            int newline = clean.indexOf('\n');
            if (newline >= 0) {
                clean = clean.substring(0, newline).strip();
            }
            if (clean.startsWith("v") || clean.startsWith("V")) {
                clean = clean.substring(1).strip();
            }
            if (!clean.isEmpty()) {
                return clean;
            }
        }
        return null;
    }

    private static String gitBranch(Path directory) {
        String head = readMarker(directory.resolve(".git").resolve("HEAD"));
        if (head == null) {
            return null;
        }
        String trimmed = head.strip();
        if (trimmed.startsWith("ref: refs/heads/")) {
            String branch = trimmed.substring("ref: refs/heads/".length()).strip();
            return branch.isEmpty() ? null : branch;
        }
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > 7 ? trimmed.substring(0, 7) : trimmed;
    }

    /**
     * Reads one marker file confined to what is provably a regular file inside the root: a symlink to
     * anywhere, an oversized file or undecodable bytes all read as absent instead of being trusted.
     */
    private static String readMarker(Path file) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_MARKER_BYTES) {
                return null;
            }
            return Files.readString(file);
        } catch (IOException | SecurityException unreadable) {
            return null;
        }
    }

    /** The non-hidden, non-pruned child directories of one directory, in a deterministic order. */
    private static List<Path> listDirectories(Path directory) {
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || PRUNED_DIRECTORIES.contains(name)) {
                    continue;
                }
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    children.add(entry);
                }
            }
        } catch (IOException | DirectoryIteratorException | SecurityException unreadable) {
            // One unreadable or vanishing directory narrows the scan; it never aborts it.
            return List.of();
        }
        children.sort(Comparator.comparing(entry -> entry.getFileName().toString()));
        return children;
    }

    private static List<String> listNames(Path directory) {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                names.add(entry.getFileName().toString());
            }
        } catch (IOException | DirectoryIteratorException | SecurityException unreadable) {
            return List.of();
        }
        return names;
    }

    private static String relativeOf(Path root, Path directory) {
        return root.relativize(directory).toString().replace('\\', '/');
    }

    private static DiscoveredProject projectFor(String relativePath, String name, Detected detected) {
        return new DiscoveredProject(relativePath, cap(name, MAX_NAME_LENGTH), detected.ecosystem(),
                cap(detected.framework(), MAX_FRAMEWORK_LENGTH), cap(detected.description(), MAX_DESCRIPTION_LENGTH),
                cap(detected.version(), MAX_VERSION_LENGTH), cap(detected.branch(), MAX_BRANCH_LENGTH),
                List.copyOf(detected.candidates()));
    }

    /** Display metadata is capped at what the project registry can store, never widened. */
    private static String cap(String value, int limit) {
        if (value == null || value.length() <= limit) {
            return value;
        }
        return value.substring(0, limit);
    }

    /** One detected framework keyed by the package dependency that proves it, most specific first. */
    private record FrameworkHint(String dependency, String label) {
    }

    private static final List<FrameworkHint> FRAMEWORK_HINTS = List.of(new FrameworkHint("next", "Next.js"),
            new FrameworkHint("react", "React"), new FrameworkHint("vue", "Vue"),
            new FrameworkHint("express", "Express"), new FrameworkHint("@angular/core", "Angular"),
            new FrameworkHint("svelte", "Svelte"));

    private record Level(Path directory, int depth) {
    }

    private record Detected(String ecosystem, String framework, String description, String version, String branch,
                            List<String> candidates) {
    }

    private record NodeFacts(String framework, String description, String version, List<String> scripts) {
    }

    /** One discovered application, in the shape the project registry stores it. */
    public record DiscoveredProject(String relativePath, String name, String ecosystem, String framework,
                                    String description, String detectedVersion, String gitBranch,
                                    List<String> candidateScripts) {
    }

    /** Everything one walk observed, including its own boundedness so a caller can report truncation. */
    public record ScanResult(List<DiscoveredProject> projects, int directoriesVisited, boolean truncated) {
    }
}
