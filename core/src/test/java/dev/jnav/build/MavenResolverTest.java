package dev.jnav.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MavenResolverTest {
    @TempDir
    Path dir;

    @Test
    void parsesListAndSourcesOutputWithWindowsLikePathsAndSuffixes() throws IOException {
        Path jar = Files.createFile(dir.resolve("lib-1.0.jar"));
        Path src = Files.createFile(dir.resolve("lib-1.0-sources.jar"));
        Path test = Files.createFile(dir.resolve("t-2.jar"));
        List<String> out = List.of(
                "",
                "The following files have been resolved:",
                "   g:lib:jar:1.0:compile:" + jar + " -- module lib [auto]",
                "   g:t:jar:2:test:" + test + " (optional)",
                "The following files have been resolved:",
                "   g:lib:jar:sources:1.0:" + src + " -- module lib (auto)",
                "The following files have NOT been resolved:",
                "   g:lib:jar:1.0:compile:" + jar);
        Resolution res = new Resolution();
        MavenResolver.parse(out, res);
        List<Artifact> as = res.artifacts();
        assertEquals(2, as.size());
        assertEquals("g:lib:1.0", as.get(0).coords());
        assertEquals(0, as.get(0).rank());
        assertEquals(src.toAbsolutePath().normalize().toString(), as.get(0).sources());
        assertEquals("g:t:2", as.get(1).coords());
        assertEquals(Artifact.TEST_COMPILE, as.get(1).rank());
        assertEquals("test", as.get(1).scope());
        assertNull(as.get(1).sources());
    }

    @Test
    void ignoresMissingFilesAndNonJars() {
        Resolution res = new Resolution();
        MavenResolver.parseLine("g:a:jar:1:compile:" + dir.resolve("missing.jar"), res);
        MavenResolver.parseLine("g:p:pom:1:import:" + dir.resolve("p.pom"), res);
        assertEquals(0, res.artifacts().size());
    }
}
