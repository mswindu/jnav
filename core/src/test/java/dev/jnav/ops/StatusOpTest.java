package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.build.ResolvedBuild;
import dev.jnav.config.Trust;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ZipsAccess;
import dev.jnav.util.Dirs;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StatusOpTest {
    @TempDir
    Path dir;

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private static String status(Path start) {
        Workspace ws = new Workspace(start, false);
        ClassIndex ix = ws.index(Duration.ofSeconds(10));
        return StatusOp.run(ws, ix);
    }

    private Artifact artifact() throws IOException {
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), "x-1", Map.of("META-INF/x.properties", "a=1\n"));
        return TestBuilds.mainDep("org.x:x:1", jar);
    }

    @Test
    void readyBuildIsListedWithItsJarCount() throws IOException {
        Path build = dir.resolve("build");
        TestBuilds.build(build, artifact());
        String out = status(build);
        assertTrue(out.contains("- build (Gradle, " + build + "): ready\n"), out);
        assertTrue(out.contains("    jars: 1, with sources from the build: 0"), out);
        assertTrue(out.contains("Index: "), out);
        assertFalse(out.contains("results may be incomplete"), out);
    }

    @Test
    void theReleaseOfEachModuleIsShownAndWhichModuleTheAnswersAreFor() throws IOException {
        Path build = dir.resolve("build");
        TestBuilds.buildOfModules(build, List.of(new ResolvedBuild.Module("", 25, true), new ResolvedBuild.Module("a", 11, false),
                new ResolvedBuild.Module("b", 17, false), new ResolvedBuild.Module("c", 17, false)), List.of(), artifact());
        String all = status(build);
        assertTrue(all.contains("    compiles for Java: 11 (a), 17 (b, c)\n") || all.contains("    compiles for Java: 11 (module a), 17 (modules b, c)\n"), all);
        assertFalse(all.contains("Answers here are for"), all);
        String one = status(Files.createDirectories(build.resolve("b")));
        assertTrue(one.contains("Answers here are for module b: its versions of libraries and its Java release, 17\n"), one);
    }

    @Test
    void hintIsShownInTheBuildAndInTheNote() throws IOException {
        Path build = dir.resolve("build");
        TestBuilds.buildWithHint(build, "pass the settings.xml of the project");
        String out = status(build);
        assertTrue(out.contains("    hint: pass the settings.xml of the project\n"), out);
        assertTrue(out.contains("- build: pass the settings.xml of the project"), out);
    }

    @Test
    void mavenBuildShowsItsSetup() throws IOException {
        Path build = Files.createDirectories(dir.resolve("build"));
        Files.writeString(build.resolve("pom.xml"),
                "<project><groupId>t</groupId><artifactId>app</artifactId><version>1</version></project>");
        TestBuilds.build(build);
        String out = status(build);
        assertTrue(out.contains("- build (Maven, " + build + "): ready\n"), out);
        assertTrue(out.contains("    settings.xml: "), out);
        assertTrue(out.contains("    local repository: "), out);
    }

    @Test
    void outdatedListIsMarked() throws IOException {
        Path build = dir.resolve("build");
        TestBuilds.build(build, artifact());
        TestBuilds.settingsGradle(build, "rootProject.name = 'changed'\n");
        String out = status(build);
        assertTrue(out.contains("): ready, outdated list\n"), out);
        assertTrue(out.contains("results may be incomplete"), out);
    }

    @Test
    void aTrustedFolderThatHoldsEverythingIsPointedOut() throws IOException {
        Path home = Files.createDirectories(Dirs.home()); // under target/, see core/pom.xml
        Trust.addEvenIfTooBroad(home);
        try {
            String out = status(dir);
            assertTrue(out.contains("warning: it is your home directory"), out);
            assertTrue(out.contains("jnav untrust \"" + home.toRealPath() + "\""), out);
        } finally {
            Trust.remove(home);
        }
    }

    @Test
    void untrustedBuildSaysHowToTrustIt() throws IOException {
        TestBuilds.settingsGradle(dir, "");
        String out = status(dir);
        assertTrue(out.contains("): untrusted\n"), out);
        assertTrue(out.contains("not trusted: run `jnav init \"" + dir.toAbsolutePath() + "\"` to allow running Gradle"), out);
    }

    @Test
    void jarsThatDoNotExistAreNotCountedButNamed() throws IOException {
        Path build = dir.resolve("build");
        TestBuilds.build(build, artifact(), TestBuilds.localJar("libs/gone.jar", build.resolve("libs/gone.jar")),
                new Artifact("tools/agent.jar", build.resolve("tools/agent.jar").toString(), null, Artifact.OTHER, "agent", true));
        String out = status(build);
        assertTrue(out.contains("    jars: 1, with sources from the build: 0"), out);
        assertTrue(out.contains("    named in the build files but missing (2): libs/gone.jar, tools/agent.jar\n"), out);
        assertTrue(out.contains("results may be incomplete") && !out.substring(out.indexOf("may be incomplete")).contains("agent"), out);
    }
}
