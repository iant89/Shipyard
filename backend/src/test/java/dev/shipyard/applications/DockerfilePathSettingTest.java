package dev.shipyard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.shipyard.common.BadRequestException;
import org.junit.jupiter.api.Test;

class DockerfilePathSettingTest {
    @Test
    void normalizesRepositoryRelativePaths() {
        assertThat(ApplicationService.dockerfilePath("./infrastructure//docker/Dockerfile.browser")).isEqualTo("infrastructure/docker/Dockerfile.browser");
        assertThat(ApplicationService.dockerfilePath("infrastructure\\docker\\Dockerfile.java")).isEqualTo("infrastructure/docker/Dockerfile.java");
        assertThat(ApplicationService.dockerfilePath("  ")).isNull();
        assertThat(ApplicationService.dockerfilePath(null)).isNull();
    }

    @Test
    void refusesPathsOutsideTheRepository() {
        assertThatThrownBy(() -> ApplicationService.dockerfilePath("/etc/Dockerfile")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> ApplicationService.dockerfilePath("../Dockerfile")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> ApplicationService.dockerfilePath("a/../../Dockerfile")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> ApplicationService.dockerfilePath("./")).isInstanceOf(BadRequestException.class);
    }
}
