package dev.shipyard.builds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import dev.shipyard.applications.ServiceConfig;
import dev.shipyard.detection.DetectionResult;
import dev.shipyard.detection.ProjectDetector;
import dev.shipyard.runtime.BuildRequest;
import dev.shipyard.runtime.ContainerRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

/** docker build gets the chosen Dockerfile with -f and the root directory as its context. */
class BuildEngineDockerfileTest {
    @TempDir Path work;

    @Test
    void buildsWithTheChosenDockerfileAndTheRootDirectoryAsContext() throws Exception {
        Path src = work.resolve("src");
        Files.createDirectories(src.resolve("worker/browser"));
        Files.createDirectories(src.resolve("infrastructure/docker"));
        Files.writeString(src.resolve("infrastructure/docker/Dockerfile.browser"), "FROM node:22-slim\n");
        ServiceConfig service = new ServiceConfig(null, null, "web", null, null, null, "worker/browser", null, null, null, null, null, null, null,
                null, null, null, 60, 1, 512, null, 0, null, null, null, "infrastructure/docker/Dockerfile.browser");
        DetectionResult detection = new ProjectDetector().detect(src, service);
        ContainerRuntime runtime = mock(ContainerRuntime.class);
        List<String> log = new ArrayList<>();

        new BuildEngine(runtime).build(new BuildEngine.BuildContext("browser", 1, src.resolve("worker/browser"), work, work.resolve("dep"), detection,
                Map.of(), Map.of(), 1, 512, false), log::add, null);

        ArgumentCaptor<BuildRequest> req = ArgumentCaptor.forClass(BuildRequest.class);
        verify(runtime).build(req.capture(), any(), any());
        assertThat(req.getValue().contextDir()).isEqualTo(src.resolve("worker/browser"));
        assertThat(req.getValue().dockerfile()).isEqualTo(src.resolve("infrastructure/docker/Dockerfile.browser"));
        assertThat(log).anyMatch(l -> l.contains("Using Dockerfile ../../infrastructure/docker/Dockerfile.browser"));
    }

    @Test
    void refusesADockerfileOutsideTheCheckout() {
        DetectionResult escaping = DetectionResult.builder().buildStrategy(dev.shipyard.detection.BuildStrategy.DOCKERFILE)
                .dockerfile("../../../etc/Dockerfile").build();
        assertThatThrownBy(() -> new BuildEngine(mock(ContainerRuntime.class)).build(new BuildEngine.BuildContext("x", 1, work.resolve("src"), work,
                work.resolve("dep"), escaping, Map.of(), Map.of(), 1, 512, false), s -> { }, null)).hasMessageContaining("escapes the repository");
    }
}
