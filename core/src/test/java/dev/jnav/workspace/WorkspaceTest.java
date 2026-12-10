package dev.jnav.workspace;

import dev.jnav.TestBuilds;
import dev.jnav.index.ZipsAccess;
import dev.jnav.ops.Lookup;
import dev.jnav.ops.Style;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Build states and the "results may be incomplete" note that makes negative answers trustworthy. */
class WorkspaceTest {
    @TempDir
    Path dir;

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private static Workspace resolved(Path start) {
        Workspace ws = new Workspace(start, false);
        ws.index(Duration.ofSeconds(10));
        return ws;
    }

    private Path jar(String name) throws IOException {
        return TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), name, Map.of("META-INF/x.properties", "a=1\n"));
    }

    private static String from(Workspace ws, String query) {
        String out = Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.CLI);
        return out.lines().filter(l -> l.startsWith("From: ")).findFirst().orElse(out);
    }

    @Test
    void buildThatNoLongerUsesAJarIsNotNamedForIt() throws IOException, InterruptedException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        Path a = dir.resolve("a");
        TestBuilds.build(a, TestBuilds.mainDep(TestBuilds.TOOL, x));
        TestBuilds.build(dir.resolve("b"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        Workspace ws = resolved(dir);
        assertEquals("From: org.x:x:1 (build: a, b)", from(ws, "org.x.Tool"));

        // build a is re-resolved without the jar: new build files, new list in the cache
        Files.writeString(a.resolve("settings.gradle"), "rootProject.name = 'a2'\n");
        TestBuilds.build(a);
        Thread.sleep(Workspace.RECHECK_MS + 200);

        assertEquals("From: org.x:x:1 (build: b)", from(ws, "org.x.Tool"));
        assertEquals("From: org.x:x:1 (build: b)", from(resolved(dir), "org.x.Tool"));
    }

    @Test
    void withoutABuildOnlyJdkClassesAreSearched() {
        Workspace ws = resolved(dir);
        assertTrue(ws.builds().isEmpty());
        String note = ws.incompleteNote();
        assertTrue(note.startsWith("Note: results may be incomplete:"), note);
        assertTrue(note.contains("only JDK classes were searched"), note);
    }

    @Test
    void untrustedBuildWithoutACachedListAsksTheUserToTrustIt() throws IOException {
        Files.writeString(dir.resolve("settings.gradle"), "");
        Workspace ws = resolved(dir);
        assertEquals(Workspace.Status.UNTRUSTED, ws.builds().get(0).status);
        String note = ws.incompleteNote();
        assertTrue(note.contains("not allowed to run Gradle there. Ask the user to run: jnav trust \"" + dir.toAbsolutePath() + "\""), note);
    }

    @Test
    void readyBuildWithoutHintHasNoNote() throws IOException {
        TestBuilds.build(dir, TestBuilds.mainDep("org.x:x:1", jar("x-1")));
        Workspace ws = resolved(dir);
        assertEquals(Workspace.Status.READY, ws.builds().get(0).status);
        assertNull(ws.incompleteNote());
    }

    @Test
    void hintOfAReadyBuildIsInTheNote() throws IOException {
        TestBuilds.buildWithHint(dir, "pass the settings.xml of the project");
        String note = resolved(dir).incompleteNote();
        assertTrue(note.contains(dir.getFileName() + ": pass the settings.xml of the project"), note);
    }

    @Test
    void changedBuildFileInAnUntrustedDirectoryServesTheLastList() throws IOException {
        TestBuilds.build(dir, TestBuilds.mainDep("org.x:x:1", jar("x-1")));
        Files.writeString(dir.resolve("settings.gradle"), "rootProject.name = 'changed'\n");

        Workspace ws = resolved(dir);
        Workspace.BuildState b = ws.builds().get(0);
        assertEquals(Workspace.Status.READY, b.status);
        assertTrue(b.stale);
        assertEquals(1, b.result.artifacts().size());
        String note = ws.incompleteNote();
        assertTrue(note.contains("using an outdated dependency list (build files changed since the last resolution, "
                + "and the directory is not trusted to run Gradle)"), note);
    }

    @Test
    void unreadableJarIsSkippedAndNamed() throws IOException {
        Path bad = Files.writeString(Files.createDirectories(dir.resolve("repo")).resolve("bad-1.jar"), "not a zip");
        TestBuilds.build(dir.resolve("build"), TestBuilds.mainDep("org.x:x:1", jar("x-1")), TestBuilds.mainDep("org.bad:bad:1", bad));

        Workspace ws = resolved(dir.resolve("build"));
        assertEquals(Workspace.Status.READY, ws.builds().get(0).status);
        String note = ws.incompleteNote();
        assertTrue(note.contains("unreadable jar skipped: org.bad:bad:1"), note);
        assertFalse(note.contains("org.x:x:1"), note);
    }

    @Test
    void listWithAJarDeletedFromDiskIsNotUsed() throws IOException {
        Path gone = jar("gone-1");
        TestBuilds.build(dir.resolve("build"), TestBuilds.mainDep("org.gone:gone:1", gone));
        Files.delete(gone);

        Workspace ws = resolved(dir.resolve("build"));
        assertEquals(Workspace.Status.UNTRUSTED, ws.builds().get(0).status);
        assertNull(ws.builds().get(0).result);
    }

    @Test
    void projectForANewerJavaThanTheRunningJdkAsksForJnavJavaHome() throws IOException {
        int newer = Runtime.version().feature() + 1;
        TestBuilds.buildForJava(dir, newer);
        String note = resolved(dir).incompleteNote();
        assertTrue(note.contains("the project compiles for Java " + newer), note);
        assertTrue(note.contains("set JNAV_JAVA_HOME to a JDK " + newer + " or newer"), note);
    }
}
