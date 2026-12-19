package dev.shipyard.detection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.shipyard.applications.ServiceConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Choosing a Dockerfile anywhere in the repository, with the root directory as the build context. */
class DockerfilePathTest {
    @TempDir Path repo;
    final ProjectDetector detector = new ProjectDetector();

    /** Like website-cloner: services in their own folders, Dockerfiles under infrastructure/docker. */
    @BeforeEach
    void layout() throws Exception {
        Files.createDirectories(repo.resolve("worker/browser"));
        Files.writeString(repo.resolve("worker/browser/package.json"), "{\"scripts\":{\"start\":\"node src/index.js\"}}");
        Files.createDirectories(repo.resolve("infrastructure/docker"));
        Files.writeString(repo.resolve("infrastructure/docker/Dockerfile.browser"), "FROM node:22-slim\nEXPOSE 8091\nVOLUME /data\n");
        Files.writeString(repo.resolve("infrastructure/docker/Dockerfile.java"), "FROM eclipse-temurin:25-jre\n");
        Files.createDirectories(repo.resolve("frontend/node_modules/x"));
        Files.writeString(repo.resolve("frontend/node_modules/x/Dockerfile"), "FROM scratch\n");
        Files.writeString(repo.resolve("Containerfile"), "FROM scratch\n");
    }

    static ServiceConfig service(String root, String dockerfile) {
        return new ServiceConfig(null, null, "web", null, null, null, root, null, null, null, null, null, null, null, null, null, null,
                60, 1, 512, null, 0, null, null, null, dockerfile);
    }

    @Test
    void listsTheRepositorysDockerfilesButNotDependencies() {
        DetectionResult r = detector.detect(repo, null);
        assertThat(r.dockerfiles()).containsExactly("Containerfile", "infrastructure/docker/Dockerfile.browser",
                "infrastructure/docker/Dockerfile.java");
    }

    @Test
    void buildsWithADockerfileOutsideTheRootDirectory() {
        DetectionResult r = detector.detect(repo, service("worker/browser", "infrastructure/docker/Dockerfile.browser"));
        assertThat(r.buildStrategy()).isEqualTo(BuildStrategy.DOCKERFILE);
        // Relative to the build context, as docker build -f needs it.
        assertThat(r.dockerfile()).isEqualTo("../../infrastructure/docker/Dockerfile.browser");
        assertThat(r.port()).isEqualTo(8091);
        assertThat(r.volumes()).containsExactly("/data");
        assertThat(r.notes()).anyMatch(n -> n.contains("infrastructure/docker/Dockerfile.browser") && n.contains("worker/browser as the build context"));
    }

    @Test
    void withoutAChoiceTheRootDirectorysDockerfileOrTheFrameworkIsUsed() throws Exception {
        assertThat(detector.detect(repo, service("worker/browser", null)).buildStrategy()).isEqualTo(BuildStrategy.NODE_SERVER);
        assertThat(detector.detect(repo, service("worker/browser", null)).dockerfile()).isNull();
        Files.writeString(repo.resolve("worker/browser/Dockerfile"), "FROM node:22\n");
        assertThat(detector.detect(repo, service("worker/browser", null)).dockerfile()).isEqualTo("Dockerfile");
    }

    @Test
    void platformYmlsDockerfileIsHonoured() throws Exception {
        Files.writeString(repo.resolve("worker/browser/platform.yml"), "build:\n  dockerfile: ../../infrastructure/docker/Dockerfile.browser\n");
        DetectionResult r = detector.detect(repo, service("worker/browser", null));
        assertThat(r.buildStrategy()).isEqualTo(BuildStrategy.DOCKERFILE);
        assertThat(r.dockerfile()).isEqualTo("../../infrastructure/docker/Dockerfile.browser");
        Files.writeString(repo.resolve("worker/browser/platform.yml"), "build:\n  dockerfile: Missing.Dockerfile\n");
        assertThat(detector.detect(repo, service("worker/browser", null)).notes()).anyMatch(n -> n.contains("does not exist"));
    }

    @Test
    void aChosenDockerfileOwnsStartupOverAProcfile() throws Exception {
        Files.writeString(repo.resolve("worker/browser/Procfile"), "web: node src/index.js\n");
        assertThat(detector.detect(repo, service("worker/browser", null)).source()).isEqualTo("PROCFILE");
        DetectionResult r = detector.detect(repo, service("worker/browser", "infrastructure/docker/Dockerfile.browser"));
        assertThat(r.source()).isEqualTo("DOCKERFILE");
        assertThat(r.startCommand()).isNotEqualTo("node src/index.js"); // not the Procfile's command
    }

    @Test
    void refusesMissingFilesAndPathsOutsideTheRepository() {
        assertThatThrownBy(() -> detector.detect(repo, service(".", "infrastructure/docker/Nope"))).hasMessageContaining("Dockerfile not found");
        assertThatThrownBy(() -> detector.detect(repo, service(".", "../outside/Dockerfile"))).hasMessageContaining("escapes the repository");
    }
}
