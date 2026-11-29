package dev.shipyard.files;

import dev.shipyard.applications.ApplicationRepository;
import dev.shipyard.applications.ServiceConfig;
import dev.shipyard.applications.ServiceRepository;
import dev.shipyard.audit.AuditActions;
import dev.shipyard.audit.AuditService;
import dev.shipyard.common.BadRequestException;
import dev.shipyard.common.CancellationToken;
import dev.shipyard.repositories.GitRepository;
import dev.shipyard.repositories.GitRepositoryStore;
import dev.shipyard.repositories.RepositoryManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Stores a deliberately small set of build/startup file overrides outside the
 * application's Git checkout. They are overlaid onto each deployment's pinned
 * source export and never written back to the remote repository.
 */
@Service
public class ApplicationFileService {
    public static final int MAX_FILE_BYTES = 256 * 1024;
    private static final int MAX_OVERRIDES = 50;
    private static final int MAX_VISIBLE_FILES = 100;

    private static final Set<String> ROOT_FILES = Set.of(
            "Dockerfile", ".dockerignore", "platform.yml", "platform.yaml", ".platform.yml", "Procfile", "package.json");

    public record FileView(String path, String content, boolean inRepository, boolean overridden, boolean editable,
                           String updatedAt, String message) {}
    public record Workspace(String rootDirectory, String branch, String commitSha, List<FileView> files) {}
    public record SaveResult(String path, String updatedAt) {}

    private final ApplicationRepository applications;
    private final ServiceRepository services;
    private final GitRepositoryStore repositories;
    private final RepositoryManager repoManager;
    private final ApplicationFileOverrideRepository overrides;
    private final AuditService audit;

    public ApplicationFileService(ApplicationRepository applications, ServiceRepository services, GitRepositoryStore repositories,
                                  RepositoryManager repoManager, ApplicationFileOverrideRepository overrides, AuditService audit) {
        this.applications = applications;
        this.services = services;
        this.repositories = repositories;
        this.repoManager = repoManager;
        this.overrides = overrides;
        this.audit = audit;
    }

    /** Lists supported source files at the current head of the configured branch. */
    public Workspace list(String applicationId) {
        applications.get(applicationId);
        ServiceConfig service = services.primary(applicationId);
        String root = normalizeRoot(service.rootDirectory());
        GitRepository repository = repositories.forApplication(applicationId);
        repoManager.cloneOrFetch(repository, ignored -> { }, new CancellationToken());
        String sha = repoManager.resolveCommit(repository, repository.branch(), ignored -> { }, new CancellationToken());

        Map<String, RepositoryManager.TreeEntry> tracked = new HashMap<>();
        for (RepositoryManager.TreeEntry entry : repoManager.listFiles(applicationId, sha)) {
            String relative = withinRoot(entry.path(), root);
            if (relative != null && isEditableRelativePath(relative)) tracked.put(relative, entry);
        }

        Map<String, ApplicationFileOverride> saved = new HashMap<>();
        for (ApplicationFileOverride override : overrides.findAll(applicationId)) {
            String relative = withinRoot(override.path(), root);
            if (relative != null && isEditableRelativePath(relative)) saved.put(relative, override);
        }

        Set<String> names = new HashSet<>(tracked.keySet());
        names.addAll(saved.keySet());
        List<String> ordered = new ArrayList<>(names);
        ordered.sort(Comparator.comparing((String path) -> !saved.containsKey(path)).thenComparing(FILE_ORDER));
        if (ordered.size() > MAX_VISIBLE_FILES) ordered = ordered.subList(0, MAX_VISIBLE_FILES);

        List<FileView> files = new ArrayList<>();
        for (String relative : ordered) {
            RepositoryManager.TreeEntry entry = tracked.get(relative);
            ApplicationFileOverride override = saved.get(relative);
            boolean inRepository = entry != null;
            boolean regularFile = !inRepository || "100644".equals(entry.mode()) || "100755".equals(entry.mode());
            boolean symbolicLink = inRepository && "120000".equals(entry.mode());
            String content = override == null ? "" : override.content();
            boolean editable = override != null || regularFile || symbolicLink;
            String message = null;
            if (override == null && inRepository && (regularFile || symbolicLink)) {
                long size = repoManager.fileSize(applicationId, sha, fullPath(root, relative));
                if (size > MAX_FILE_BYTES) {
                    editable = false;
                    message = "File exceeds the 256 KiB editor limit. Edit it in your Git repository instead.";
                } else {
                    try {
                        content = repoManager.readFile(applicationId, sha, fullPath(root, relative), MAX_FILE_BYTES, size);
                        if (symbolicLink) message = "Saving replaces this symbolic link with a regular file in Shipyard's build context.";
                    } catch (BadRequestException e) {
                        // The repository version is not editable text; saving replaces it with a text file.
                        content = "";
                        editable = true;
                        message = "Could not load the repository text: " + e.getMessage() + " Saving replaces it in Shipyard's build context.";
                    }
                }
            } else if (override == null && inRepository && !regularFile) {
                editable = false;
                message = "Submodules cannot be edited here.";
            }
            files.add(new FileView(relative, content, inRepository, override != null, editable,
                    override == null ? null : override.updatedAt(), message));
        }
        return new Workspace(displayRoot(root), repository.branch(), sha, List.copyOf(files));
    }

    /** Saves or creates one supported file override. */
    public SaveResult save(String applicationId, String path, String content) {
        applications.get(applicationId);
        if (content == null) throw new BadRequestException("File contents are required");
        if (content.indexOf('\0') >= 0) throw new BadRequestException("Binary files are not supported by the editor");
        int size = content.getBytes(StandardCharsets.UTF_8).length;
        if (size > MAX_FILE_BYTES) throw new BadRequestException("File is too large (maximum 256 KiB)");

        String relative = normalizeFilePath(path);
        if (!isEditableRelativePath(relative)) {
            throw new BadRequestException("Supported files are Dockerfile, .dockerignore, platform.yml variants, Procfile, package.json and .sh startup scripts");
        }
        String fullPath = fullPath(normalizeRoot(services.primary(applicationId).rootDirectory()), relative);
        validateRepositoryPath(fullPath);
        if (overrides.find(applicationId, fullPath).isEmpty() && overrides.count(applicationId) >= MAX_OVERRIDES) {
            throw new BadRequestException("An application can have at most " + MAX_OVERRIDES + " local build file overrides");
        }

        ApplicationFileOverride saved = overrides.save(applicationId, fullPath, content);
        audit.record(AuditActions.APPLICATION_FILE_CHANGED, "APPLICATION", applicationId,
                Map.of("path", relative, "bytes", size));
        return new SaveResult(relative, saved.updatedAt());
    }

    /** Removes the Shipyard override and exposes the repository's version again. */
    public void reset(String applicationId, String path) {
        applications.get(applicationId);
        String relative = normalizeFilePath(path);
        if (!isEditableRelativePath(relative)) throw new BadRequestException("Unsupported build or startup file");
        String fullPath = fullPath(normalizeRoot(services.primary(applicationId).rootDirectory()), relative);
        validateRepositoryPath(fullPath);
        if (overrides.delete(applicationId, fullPath)) {
            audit.record(AuditActions.APPLICATION_FILE_CHANGED, "APPLICATION", applicationId,
                    Map.of("path", relative, "change", "reset-to-repository"));
        }
    }

    /** Applies saved local files to an already-exported commit before detection/build. */
    public int applyOverrides(String applicationId, Path sourceDirectory) {
        List<ApplicationFileOverride> saved = overrides.findAll(applicationId);
        if (saved.isEmpty()) return 0;
        String root = normalizeRoot(services.primary(applicationId).rootDirectory());
        Path source = sourceDirectory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(source)) throw new IllegalStateException("Build source directory must not be a symbolic link");
        int applied = 0;
        for (ApplicationFileOverride override : saved) {
            String path = validateRepositoryPath(override.path());
            String relative = withinRoot(path, root);
            if (relative == null) continue; // An override saved for a different configured root is dormant.
            if (!isEditableRelativePath(relative)) {
                throw new IllegalStateException("Unsupported saved build file path: " + path);
            }
            Path relativePath = Path.of(path);
            Path target = source.resolve(relativePath).normalize();
            if (!target.startsWith(source)) throw new IllegalStateException("Build file escapes the repository: " + path);
            ensureSafeParents(source, relativePath);
            try {
                Files.createDirectories(target.getParent());
                // Re-check after creating parents, then replace a leaf symlink itself rather than
                // following it. Parent symlinks are always rejected by ensureSafeParents.
                ensureSafeParents(source, relativePath);
                if (Files.isSymbolicLink(target)) Files.delete(target);
                else if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Build file target is not a regular file: " + path);
                }
                Files.writeString(target, override.content(), StandardCharsets.UTF_8);
                if (path.endsWith(".sh")) makeExecutable(target);
                applied++;
            } catch (IOException e) {
                throw new UncheckedIOException("Could not apply local build file override " + path, e);
            }
        }
        return applied;
    }

    /** Normalised repository-relative root directory; the empty string represents '.'. */
    private static String normalizeRoot(String input) {
        if (input == null || input.isBlank() || input.strip().equals(".")) return "";
        String root = normalizeSegments(input.strip(), "Root directory", true);
        return root;
    }

    private static String displayRoot(String root) {
        return root.isEmpty() ? "." : root;
    }

    private static String normalizeFilePath(String input) {
        if (input == null || input.isBlank()) throw new BadRequestException("File path is required");
        String path = input.strip();
        if (path.length() > 512) throw new BadRequestException("File path is too long");
        String normalized = normalizeSegments(path, "File path", false);
        if (normalized.isEmpty()) throw new BadRequestException("File path is required");
        return normalized;
    }

    private static String normalizeSegments(String input, String label, boolean allowDot) {
        if (input.indexOf('\\') >= 0 || input.indexOf(':') >= 0 || input.startsWith("/")) {
            throw new BadRequestException(label + " must be a relative path using '/'");
        }
        List<String> parts = new ArrayList<>();
        for (String part : input.split("/", -1)) {
            if (part.isEmpty() || part.equals(".")) {
                if (allowDot) continue;
                throw new BadRequestException(label + " contains an empty or '.' path segment");
            }
            if (part.equals("..")) throw new BadRequestException(label + " cannot contain '..'");
            if (part.length() > 255 || part.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
                throw new BadRequestException(label + " contains an invalid path segment");
            }
            if (part.equalsIgnoreCase(".git") || part.equalsIgnoreCase(".shipyard")) {
                throw new BadRequestException(label + " cannot target Shipyard metadata directories");
            }
            parts.add(part);
        }
        return String.join("/", parts);
    }

    private static String withinRoot(String repositoryPath, String root) {
        if (repositoryPath == null || repositoryPath.indexOf('\\') >= 0 || repositoryPath.startsWith("/")) return null;
        if (root.isEmpty()) return repositoryPath;
        String prefix = root + "/";
        return repositoryPath.startsWith(prefix) ? repositoryPath.substring(prefix.length()) : null;
    }

    private static String fullPath(String root, String relative) {
        return root.isEmpty() ? relative : root + "/" + relative;
    }

    /** Paths users may select relative to the application's configured root. */
    private static boolean isEditableRelativePath(String path) {
        if (path == null || path.isBlank() || path.length() > 512 || !path.equals(path.strip())) return false;
        try {
            if (!path.equals(normalizeSegments(path, "File path", false))) return false;
        } catch (BadRequestException e) {
            return false;
        }
        if (ROOT_FILES.contains(path)) return true;
        // package.json in a workspace is also build/start configuration.
        return (path.endsWith("/package.json") && path.split("/").length <= 6) || isShellScriptPath(path);
    }

    private static boolean isShellScriptPath(String path) {
        return path.endsWith(".sh") && path.length() <= 512 && path.split("/").length <= 8;
    }

    /** Canonical, traversal-free path in the repository. */
    private static String validateRepositoryPath(String input) {
        return normalizeSegments(input, "File path", false);
    }

    private static final Comparator<String> FILE_ORDER = Comparator
            .comparingInt((String p) -> switch (p) {
                case "Dockerfile" -> 0;
                case "platform.yml", "platform.yaml", ".platform.yml" -> 1;
                case "Procfile" -> 2;
                case "package.json" -> 3;
                case ".dockerignore" -> 4;
                default -> 5;
            })
            .thenComparing(String::compareToIgnoreCase);

    private static void ensureSafeParents(Path source, Path relative) {
        Path current = source;
        int last = relative.getNameCount() - 1;
        for (int i = 0; i < last; i++) {
            current = current.resolve(relative.getName(i));
            if (!current.normalize().startsWith(source) || Files.isSymbolicLink(current)) {
                throw new IllegalStateException("Build file path traverses a symbolic link");
            }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Build file parent is not a directory: " + current.getFileName());
            }
        }
    }

    private static void makeExecutable(Path path) {
        try {
            Set<PosixFilePermission> permissions = new HashSet<>(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS));
            permissions.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(path, permissions);
        } catch (UnsupportedOperationException | IOException e) {
            // Non-POSIX filesystems can still run a script as `sh path`; best effort only.
            path.toFile().setExecutable(true, false);
        }
    }
}
