package dev.jnav.build;

import dev.jnav.TestBuilds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BuildDiscoveryTest {
    @TempDir
    Path home;

    @Test
    void sampleSkipsTheSystemFoldersOfAHomeDirectory() throws IOException {
        TestBuilds.settingsGradle(home.resolve("AppData").resolve("cached"), "");
        TestBuilds.settingsGradle(home.resolve("Library").resolve("cached"), "");
        Path mine = TestBuilds.settingsGradle(home.resolve("code").resolve("mine"), "").getParent();

        // more builds allowed than there are: only the skipped folders may be missing
        List<Path> found = BuildDiscovery.sample(home, 10, Duration.ofMinutes(1)).stream().map(BuildRoot::dir).toList();

        assertEquals(List.of(mine), found);
    }
}
