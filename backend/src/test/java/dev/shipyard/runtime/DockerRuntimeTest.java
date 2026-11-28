package dev.shipyard.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.shipyard.common.CancellationToken;
import dev.shipyard.config.PlatformProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DockerRuntimeTest {
    @TempDir Path tmp;

    @Test
    void addsNoCacheOnlyWhenRequested() throws IOException {
        DockerRuntime runtime = fakeDocker();
        for (boolean noCache : List.of(false, true)) {
            for (boolean export : List.of(false, true)) {
                BuildRequest request = new BuildRequest(tmp, tmp.resolve("Dockerfile"), export ? null : "test:latest",
                        export ? "export" : null, export ? tmp.resolve("dist") : null, Map.of(), Map.of(), 1, 512, noCache);
                List<String> args = new ArrayList<>();
                runtime.build(request, args::add, new CancellationToken());
                assertThat(args).startsWith("build").contains("--pull", export ? "--output" : "-t");
                assertThat(args.contains("--no-cache")).isEqualTo(noCache);
            }
        }
    }

    @Test
    void clearsOnlyUnusedBuilderCache() throws IOException {
        fakeDocker().clearBuildCache();
        assertThat(Files.readAllLines(tmp.resolve("args"))).containsExactly("builder", "prune", "--all", "--force");
    }

    private DockerRuntime fakeDocker() throws IOException {
        Path docker = tmp.resolve("docker");
        Files.writeString(docker, """
                #!/bin/sh
                printf '%s\\n' "$@" > "${0%/*}/args"
                cat "${0%/*}/args"
                """);
        Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
        PlatformProperties props = mock(PlatformProperties.class);
        when(props.dockerBinary()).thenReturn(docker.toString());
        return new DockerRuntime(props);
    }

    @Test
    void parsesDockerSizes() {
        assertThat(DockerRuntime.parseSize("0B")).isZero();
        assertThat(DockerRuntime.parseSize("1.5kB")).isEqualTo(1500);
        assertThat(DockerRuntime.parseSize("312MiB")).isEqualTo(312L * 1024 * 1024);
        assertThat(DockerRuntime.parseSize("1GiB")).isEqualTo(1024L * 1024 * 1024);
    }
}
