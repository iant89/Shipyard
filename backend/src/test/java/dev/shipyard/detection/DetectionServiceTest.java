package dev.shipyard.detection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.shipyard.config.PlatformProperties;
import dev.shipyard.repositories.RepositoryManager;
import dev.shipyard.security.SecretCipher;
import dev.shipyard.storage.StorageLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The wizard's detection log: one line per step, git's own progress, the result, and never a credential. */
class DetectionServiceTest {
    @TempDir Path data;
    @TempDir Path repo;

    DetectionService service() {
        PlatformProperties props = new PlatformProperties(data.toString(), null, null, null, null, null, null, null, false, null, null,
                0, 0, 0, true, null, null, null, 80, false, null);
        StorageLayout layout = new StorageLayout(props);
        SecretCipher cipher = new SecretCipher(layout);
        return new DetectionService(new ProjectDetector(), new RepositoryManager(props, layout, cipher), layout, props, cipher);
    }

    static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "user.email=t@example.com", "-c", "user.name=T"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        p.waitFor(30, TimeUnit.SECONDS);
    }

    @Test
    void logsEachStepAndTheResult() throws Exception {
        git(repo, "init", "-q", "-b", "main");
        Files.writeString(repo.resolve("index.html"), "<h1>hi</h1>");
        git(repo, "add", ".");
        git(repo, "commit", "-q", "-m", "first");
        List<String> log = new CopyOnWriteArrayList<>();

        List<String> phases = new CopyOnWriteArrayList<>();
        DetectionService.Preview p = service().preview("file://" + repo, "main", null, null, log::add,
                (phase, percent) -> phases.add(phase + ":" + percent));
        // Starts cloning (percentage unknown), finishes the clone at 100%, then inspects.
        assertThat(phases.get(0)).isEqualTo("clone:null");
        assertThat(phases).containsSubsequence("clone:100", "inspect:null");
        assertThat(phases.get(phases.size() - 1)).isEqualTo("inspect:null");

        assertThat(p.detection().buildStrategy()).isNotNull();
        assertThat(log.get(0)).startsWith("Listing branches of file://");
        assertThat(log).anyMatch(l -> l.startsWith("Found 1 branch; using main"))
                .anyMatch(l -> l.startsWith("$ git clone --depth 1"))
                .anyMatch(l -> l.startsWith("Checked out main at " + p.commitSha().substring(0, 12)))
                .anyMatch(l -> l.startsWith("Inspecting files"));
        assertThat(log.get(log.size() - 1)).startsWith("Detected ");
    }

    @Test
    void logsTheFailure() {
        List<String> log = new CopyOnWriteArrayList<>();
        assertThatThrownBy(() -> service().preview("file://" + repo.resolve("missing"), "main", null, null, log::add));
        assertThat(log.get(log.size() - 1)).startsWith("Failed: ");
    }

    @Test
    void neverLogsCredentials() {
        assertThat(DetectionService.redact("$ git clone https://user:ghp_secret123@github.com/a/b", null))
                .isEqualTo("$ git clone https://***@github.com/a/b");
        assertThat(DetectionService.redact("fatal: token ghp_secret123 rejected", "ghp_secret123")).isEqualTo("fatal: token *** rejected");
    }
}
