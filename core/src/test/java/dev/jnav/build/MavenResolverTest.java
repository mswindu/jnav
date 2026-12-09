package dev.jnav.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    @Test
    void standInsSkippedInTheList() throws IOException {
        Path tail = Files.createDirectories(dir.resolve("tail"));
        Path fake = Files.createFile(tail.resolve("core-1.jar"));
        Path real = Files.createFile(dir.resolve("real-1.jar"));
        Resolution res = new Resolution();
        res.ignoreUnder = tail;
        MavenResolver.parse(List.of("   demo:core:jar:1:compile:" + fake + " -- module core (auto)",
                "   g:real:jar:1:compile:" + real), res);
        assertEquals(List.of("g:real:1"), res.artifacts().stream().map(Artifact::coords).toList());
    }

    @Test
    void treeGivesModulesAndStandInsForSiblingDependencies() throws IOException {
        List<String> tree = List.of(
                "demo:maven-multi:pom:1.0-SNAPSHOT",
                "demo:core:jar:1.0-SNAPSHOT",
                "+- com.fasterxml.jackson.core:jackson-databind:jar:2.23.0:compile",
                "|  \\- com.fasterxml.jackson.core:jackson-core:jar:2.23.0:compile",
                "\\- org.slf4j:slf4j-api:jar:2.0.9:compile (optional)",
                "demo:app:war:1.0-SNAPSHOT",
                "+- demo:core:jar:1.0-SNAPSHOT:compile",
                "|  \\- com.fasterxml.jackson.core:jackson-databind:jar:2.23.0:compile",
                "+- demo:core:test-jar:tests:1.0-SNAPSHOT:test",
                "+- demo:core:jar:0.9:compile",
                "\\- demo:maven-multi:pom:1.0-SNAPSHOT:import",
                "");
        MavenResolver.Tree t = MavenResolver.parseTree(tree);
        assertEquals(java.util.Set.of("demo:maven-multi:1.0-SNAPSHOT", "demo:core:1.0-SNAPSHOT", "demo:app:1.0-SNAPSHOT"), t.modules());
        assertEquals(java.util.Set.of("demo:core:1.0-SNAPSHOT", "demo:maven-multi:1.0-SNAPSHOT"), t.siblingDeps());
        Path repo = dir.resolve("repo");
        MavenResolver.writeStandIns(t, repo);
        Path v = repo.resolve("demo/core/1.0-SNAPSHOT");
        assertTrue(Files.isRegularFile(v.resolve("core-1.0-SNAPSHOT.jar")));
        assertTrue(Files.isRegularFile(v.resolve("core-1.0-SNAPSHOT-tests.jar")));
        assertFalse(Files.exists(repo.resolve("demo/core/0.9")), "a released version of a module is a real dependency");
        assertFalse(Files.exists(repo.resolve("demo/maven-multi")), "POMs come from the build itself");
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(v.resolve("core-1.0-SNAPSHOT.jar").toFile())) {
            assertEquals(0, z.size());
        }
    }

    @Test
    void treeIsNotNeededForASingleModuleBuild() throws IOException {
        Files.writeString(dir.resolve("pom.xml"), "<project><artifactId>solo</artifactId></project>");
        assertFalse(MavenResolver.mentionsModule("[ERROR] Could not resolve dependencies for project g:solo:jar:1: "
                + "The following artifacts could not be resolved: g:solo:jar:2 (absent)", dir));
        Path m = Files.createDirectories(dir.resolve("core"));
        Files.writeString(m.resolve("pom.xml"), "<project><artifactId>core</artifactId></project>");
        assertTrue(MavenResolver.mentionsModule("[ERROR] Failed to execute goal x on project app: Could not resolve dependencies for "
                + "project g:app:jar:1: The following artifacts could not be resolved: g:core:jar:1 (absent)", dir));
        assertFalse(MavenResolver.mentionsModule("[ERROR] Failed to execute goal x on project app: Could not resolve dependencies for "
                + "project g:app:jar:1: The following artifacts could not be resolved: org.x:lib:jar:1 (absent)", dir));
    }

    @Test
    void siblingMentionIgnoresTheFailingProjectItself() {
        java.util.Set<String> ga = java.util.Set.of("demo:app:", "demo:core:");
        assertFalse(MavenResolver.mentionsAny("[ERROR] Failed to execute goal x on project app: Could not resolve dependencies for "
                + "project demo:app:jar:1.0: The following artifacts could not be resolved: org.x:y:jar:1 (absent)", ga));
        assertTrue(MavenResolver.mentionsAny("[ERROR] Failed to execute goal x on project app: Could not resolve dependencies for "
                + "project demo:app:jar:1.0: The following artifacts could not be resolved: demo:core:jar:1.0 (absent)", ga));
        assertTrue(MavenResolver.mentionsAny("[ERROR] Could not resolve dependencies for project demo:app:jar:1.0\n"
                + "[ERROR] dependency: demo:core:jar:1.0 (compile)", ga));
    }
}
