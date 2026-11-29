package dev.shipyard.detection;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class GitCloneProgressTest {
    @Test
    void weighsGitsStagesIntoOneRisingPercentage() {
        GitCloneProgress p = new GitCloneProgress();
        List<Integer> seen = new ArrayList<>();
        for (String line : List.of(
                "Cloning into '/var/lib/shipyard/builds/detect-1'...",
                "remote: Enumerating objects: 214, done.",
                "remote: Counting objects: 100% (214/214), done.",
                "remote: Compressing objects:  50% (94/187)",
                "remote: Compressing objects: 100% (187/187), done.",
                "Receiving objects:   0% (1/214)",
                "Receiving objects:  48% (103/214), 900.00 KiB | 1.70 MiB/s",
                "Receiving objects: 100% (214/214), 1.82 MiB | 6.10 MiB/s, done.",
                "Resolving deltas:  50% (10/21)",
                "Resolving deltas: 100% (21/21), done.",
                "Updating files:  40% (40/100)",
                "Updating files: 100% (100/100), done.")) {
            Integer v = p.accept(line);
            if (v != null) seen.add(v);
        }
        assertThat(seen).containsExactly(5, 10, 46, 85, 90, 95, 97, 100);
    }

    @Test
    void neverGoesBackwardsAndIgnoresOtherLines() {
        GitCloneProgress p = new GitCloneProgress();
        assertThat(p.accept("Receiving objects:  60% (6/10)")).isEqualTo(55);
        assertThat(p.accept("remote: Compressing objects: 100% (5/5)")).isNull();
        assertThat(p.accept("Receiving objects:  60% (6/10)")).isNull();
        assertThat(p.accept("warning: redirecting to https://github.com/a/b.git/")).isNull();
        assertThat(p.accept(null)).isNull();
    }
}
