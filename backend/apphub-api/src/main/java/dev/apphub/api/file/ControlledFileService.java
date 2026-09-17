package dev.apphub.api.file;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.file.ControlledFilePolicy;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import dev.apphub.core.project.ProjectRoot;
import dev.apphub.core.project.ProjectRootRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;

/**
 * Reads and writes ordinary project files inside the registered root boundary. The client never supplies an
 * absolute path or a root: only the project identity and a root-relative path, which is resolved against the
 * stored root and re-checked after following links.
 */
@Service
public class ControlledFileService {
    private final ProjectRepository projects;
    private final ProjectRootRepository roots;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;
    private final AuditService audit;

    public ControlledFileService(ProjectRepository projects, ProjectRootRepository roots,
                                 ProjectAuthorizationService authorization, ActorService actors, AuditService audit) {
        this.projects = projects;
        this.roots = roots;
        this.authorization = authorization;
        this.actors = actors;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public FileView read(long projectId, String relativePath) {
        authorization.require(actors.currentUserId(), projectId, ProjectAction.VIEW);
        String ordinaryPath = ControlledFilePolicy.requireOrdinaryRelativePath(relativePath);
        Path target = resolveExisting(projectId, ordinaryPath);
        byte[] bytes = readRegularFile(target);
        String content = ControlledFilePolicy.requireReadableContent(bytes);
        return new FileView(ordinaryPath, content, ControlledFilePolicy.etagFor(bytes), true);
    }

    /**
     * Replaces an existing ordinary file atomically. The precondition is the current content digest, so a
     * concurrent writer is reported as 412 instead of being silently overwritten.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FileView write(long projectId, String relativePath, String content, String ifMatch, String traceId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.EDIT);
        String ordinaryPath = ControlledFilePolicy.requireOrdinaryRelativePath(relativePath);
        if (ifMatch == null || ifMatch.isBlank()) {
            throw new DomainException(400, "INVALID_REQUEST",
                    "If-Match with the current file ETag is required; a missing precondition is never accepted.");
        }
        byte[] replacement = ControlledFilePolicy.requireClassifiableContent(content);
        Path target = resolveExisting(projectId, ordinaryPath);
        byte[] current = readRegularFile(target);
        if (!ControlledFilePolicy.etagFor(current).equals(ifMatch.trim())) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The file changed; reload it before saving so the draft is not silently lost.");
        }
        replaceAtomically(target, replacement);
        byte[] written = readRegularFile(target);
        audit.record(actorId, projectId, "FILE_WRITE", "FILE", ordinaryPath, "SUCCESS",
                "Replaced an ordinary project file atomically.", traceId);
        return new FileView(ordinaryPath, new String(written, java.nio.charset.StandardCharsets.UTF_8),
                ControlledFilePolicy.etagFor(written), true);
    }

    /** Resolves inside the registered root, following links, and refuses anything outside it. */
    private Path resolveExisting(long projectId, String relativePath) {
        Project project = projects.findById(projectId)
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found."));
        ProjectRoot root = roots.findById(project.getRootId())
                .orElseThrow(() -> new DomainException(404, "PROJECT_NOT_FOUND", "The project root was not found."));
        Path rootReal;
        Path projectReal;
        try {
            rootReal = Path.of(root.getCanonicalPath()).toRealPath();
            projectReal = rootReal.resolve(project.getRelativePath()).toRealPath();
        } catch (IOException | RuntimeException unavailable) {
            throw new DomainException(404, "PROJECT_NOT_FOUND", "The project directory is not reachable.");
        }
        if (!projectReal.startsWith(rootReal)) {
            throw new DomainException(404, "PROJECT_NOT_FOUND", "The project directory left its registered root.");
        }
        Path candidate = projectReal.resolve(relativePath);
        Path parent = candidate.getParent();
        if (parent == null) {
            throw new DomainException(400, "INVALID_PATH", "relativePath must name a file inside the project.");
        }
        Path parentReal;
        try {
            parentReal = parent.toRealPath();
        } catch (IOException missingParent) {
            throw new DomainException(404, "FILE_NOT_FOUND", "The file was not found.");
        }
        if (!parentReal.startsWith(projectReal)) {
            throw new DomainException(403, "SECRET_PATH_FORBIDDEN",
                    "The path escapes the project directory through a link.");
        }
        Path target = parentReal.resolve(candidate.getFileName().toString());
        if (Files.isSymbolicLink(target)) {
            throw new DomainException(403, "SECRET_PATH_FORBIDDEN",
                    "Symbolic links are not ordinary files; the real target is never followed.");
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new DomainException(404, "FILE_NOT_FOUND", "The file was not found.");
        }
        requireSingleLink(target);
        return target;
    }

    /** A file with extra hard links has aliases outside the checked path, so it is refused. */
    private static void requireSingleLink(Path target) {
        try {
            Object links = Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            if (links instanceof Number count && count.longValue() != 1) {
                throw new DomainException(403, "SECRET_PATH_FORBIDDEN",
                        "A hard-linked file has aliases outside the project and is not served.");
            }
        } catch (UnsupportedOperationException | IllegalArgumentException noUnixAttributes) {
            // A filesystem without link counts cannot be checked, so the write below still refuses links.
        } catch (IOException unreadable) {
            throw new DomainException(404, "FILE_NOT_FOUND", "The file was not found.");
        }
    }

    private static byte[] readRegularFile(Path target) {
        try {
            long size = Files.size(target);
            if (size > ControlledFilePolicy.MAX_BYTES) {
                throw new DomainException(413, "CONTENT_TOO_LARGE",
                        "Ordinary file content is limited to " + ControlledFilePolicy.MAX_BYTES + " UTF-8 bytes.");
            }
            return Files.readAllBytes(target);
        } catch (IOException unreadable) {
            throw new DomainException(404, "FILE_NOT_FOUND", "The file was not found.");
        }
    }

    /**
     * Writes a same-directory temporary file and atomically replaces the target, so a failure leaves the
     * previous content intact. The link and type checks are repeated immediately before the move.
     */
    private static void replaceAtomically(Path target, byte[] content) {
        Path directory = target.getParent();
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, ".apphub-write-", ".tmp");
            Files.setPosixFilePermissions(temporary, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.write(java.nio.ByteBuffer.wrap(content));
                channel.force(true);
            }
            if (Files.isSymbolicLink(target)) {
                throw new DomainException(403, "SECRET_PATH_FORBIDDEN",
                        "The target became a symbolic link; the replacement is refused.");
            }
            requireSingleLink(target);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            temporary = null;
        } catch (IOException failure) {
            throw new DomainException(500, "INTERNAL_ERROR", "The file could not be replaced.");
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // Leftover temporary files are inert and carry no secret content.
                }
            }
        }
    }

    public record FileView(String relativePath, String content, String etag, boolean editable) {
    }
}
