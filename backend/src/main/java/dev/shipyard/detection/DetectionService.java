package dev.shipyard.detection;

import dev.shipyard.applications.ServiceConfig;
import dev.shipyard.common.BadRequestException;
import dev.shipyard.common.ProcessRunner;
import dev.shipyard.config.PlatformProperties;
import dev.shipyard.repositories.GitRepository;
import dev.shipyard.repositories.RepositoryManager;
import dev.shipyard.security.SecretCipher;
import dev.shipyard.storage.StorageLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Detection preview for the Add Application wizard: shallow-clones the branch
 * into a scratch directory, runs the detector (reading files only, nothing
 * is executed) and deletes the clone.
 */
@Service
public class DetectionService {
    public record Preview(String repository, String branch, String commitSha, List<String> branches, DetectionResult detection) {}

    /** Where a detection is: {@code clone} (with an overall percentage once git reports one) or {@code inspect}. */
    public interface ProgressListener {
        /** @param percent 0–100, or null while unknown */
        void progress(String phase, Integer percent);
    }

    private final ProjectDetector detector;
    private final RepositoryManager repositories;
    private final StorageLayout layout;
    private final PlatformProperties props;
    private final SecretCipher cipher;

    public DetectionService(ProjectDetector detector, RepositoryManager repositories, StorageLayout layout, PlatformProperties props,
                            SecretCipher cipher) {
        this.detector = detector;
        this.repositories = repositories;
        this.layout = layout;
        this.props = props;
        this.cipher = cipher;
    }

    public List<String> branches(String repository, String accessToken) {
        return repositories.getBranches(repository, encrypt(accessToken));
    }

    public Preview preview(String repository, String branch, String accessToken, String rootDirectory) {
        return preview(repository, branch, accessToken, rootDirectory, null);
    }

    /**
     * @param log receives a line per step (branch lookup, git clone progress, inspection, result) for the
     *            wizard's live log; credentials never appear in it
     */
    public Preview preview(String repository, String branch, String accessToken, String rootDirectory, Consumer<String> log) {
        return preview(repository, branch, accessToken, rootDirectory, log, null);
    }

    /** As above, also reporting the phase and the clone's percentage complete. */
    public Preview preview(String repository, String branch, String accessToken, String rootDirectory, Consumer<String> log,
                           ProgressListener progress) {
        return preview(repository, branch, accessToken, rootDirectory, null, log, progress);
    }

    /** @param dockerfilePath a Dockerfile relative to the repository root, as the wizard's Dockerfile choice sets it */
    public Preview preview(String repository, String branch, String accessToken, String rootDirectory, String dockerfilePath,
                           Consumer<String> log, ProgressListener progress) {
        boolean root = rootDirectory != null && !rootDirectory.isBlank();
        boolean df = dockerfilePath != null && !dockerfilePath.isBlank();
        ServiceConfig explicit = !root && !df ? null
                : new ServiceConfig(null, null, "web", null, null, null, root ? rootDirectory : ".", null, null, null, null, null, null, null,
                null, null, null, 60, 1, 512, null, 0, null, null, null, df ? dockerfilePath.strip() : null);
        return run(repository, branch, accessToken, explicit, log, progress);
    }

    Preview preview(String repository, String branch, String accessToken, ServiceConfig explicit) {
        return run(repository, branch, accessToken, explicit, null, null);
    }

    private Preview run(String repository, String branch, String accessToken, ServiceConfig explicit, Consumer<String> sink,
                        ProgressListener listener) {
        Consumer<String> log = sink == null ? s -> { } : s -> sink.accept(redact(s, accessToken));
        ProgressListener progress = listener == null ? (phase, percent) -> { } : listener;
        try {
            return clone(repository, branch, accessToken, explicit, log, progress);
        } catch (RuntimeException e) {
            log.accept("Failed: " + e.getMessage());
            throw e;
        }
    }

    private Preview clone(String repository, String branch, String accessToken, ServiceConfig explicit, Consumer<String> log,
                          ProgressListener progress) {
        progress.progress("clone", null);
        String url = RepositoryManager.normalizeUrl(repository);
        String enc = encrypt(accessToken);
        log.accept("Listing branches of " + redact(url, accessToken) + (enc == null ? "" : " (with access token)"));
        List<String> branches = repositories.getBranches(url, enc);
        if (branches.isEmpty()) throw new BadRequestException("Repository has no branches or is not accessible");
        String b = branch == null || branch.isBlank() ? (branches.contains("main") ? "main" : branches.contains("master") ? "master" : branches.get(0)) : branch;
        if (!branches.contains(b)) throw new BadRequestException("Branch not found: " + b);
        log.accept("Found " + branches.size() + " branch" + (branches.size() == 1 ? "" : "es") + "; using " + b);
        Path dir = layout.root().resolve("builds").resolve("detect-" + System.nanoTime());
        try {
            List<String> cmd = new ArrayList<>(List.of(props.gitBinary(), "clone", "--progress", "--depth", "1", "--single-branch", "--branch", b, url,
                    dir.toString()));
            log.accept("$ git clone --depth 1 --single-branch --branch " + b + " " + redact(url, accessToken));
            GitCloneProgress cloneProgress = new GitCloneProgress();
            ProcessRunner.Result clone = ProcessRunner.run(cmd, null, authEnv(accessToken), Duration.ofMinutes(5), line -> {
                log.accept(line);
                Integer p = cloneProgress.accept(line);
                if (p != null) progress.progress("clone", p);
            }, null);
            if (!clone.ok()) {
                throw new ProcessRunner.CommandException("git clone failed (exit " + clone.exitCode() + "): " + redact(clone.output().strip(), accessToken),
                        clone.exitCode());
            }
            String sha = ProcessRunner.check(List.of(props.gitBinary(), "-C", dir.toString(), "rev-parse", "HEAD"), null, Map.of(), Duration.ofSeconds(30)).strip();
            log.accept("Checked out " + b + " at " + sha.substring(0, Math.min(12, sha.length())));
            progress.progress("clone", 100);
            progress.progress("inspect", null);
            log.accept("Inspecting files" + (explicit != null && explicit.rootDirectory() != null ? " in " + explicit.rootDirectory() : "")
                    + " (nothing is executed)…");
            DetectionResult result = detector.detect(dir, explicit);
            result.notes().forEach(n -> log.accept("note: " + n));
            log.accept(result.buildStrategy() == null ? "No framework detected"
                    : "Detected " + (result.framework() == null ? String.valueOf(result.buildStrategy()) : result.framework())
                    + " (" + result.projectType() + ", via " + result.source() + ")");
            return new Preview(RepositoryManager.fullName(url), b, sha, branches, result);
        } finally {
            StorageLayout.deleteRecursively(dir);
        }
    }

    private static final Pattern USERINFO = Pattern.compile("(https?://)[^/@\\s]+@");

    /** Removes credentials from a log line: the access token and any user:password@ in URLs. */
    static String redact(String line, String accessToken) {
        String out = line == null ? "" : USERINFO.matcher(line).replaceAll("$1***@");
        if (accessToken != null && !accessToken.isBlank()) out = out.replace(accessToken.strip(), "***");
        return out;
    }

    public List<String> branchesFor(GitRepository repo) {
        return repositories.getBranches(repo.url(), repo.accessTokenEnc());
    }

    /** Re-detects an existing application's current branch head. */
    public DetectionResult detectFor(GitRepository repo, ServiceConfig service) {
        String token = repo.accessTokenEnc() == null ? null : cipher.decrypt(repo.accessTokenEnc());
        return preview(repo.url(), repo.branch(), token, service).detection();
    }

    private String encrypt(String token) {
        return token == null || token.isBlank() ? null : cipher.encrypt(token.strip());
    }

    private static Map<String, String> authEnv(String token) {
        Map<String, String> env = new HashMap<>();
        if (token != null && !token.isBlank()) {
            String basic = Base64.getEncoder().encodeToString(("x-access-token:" + token.strip()).getBytes(StandardCharsets.UTF_8));
            env.put("GIT_CONFIG_COUNT", "1");
            env.put("GIT_CONFIG_KEY_0", "http.extraHeader");
            env.put("GIT_CONFIG_VALUE_0", "Authorization: Basic " + basic);
        }
        return env;
    }
}
