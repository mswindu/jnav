package dev.jnav.workspace;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.build.ResolvedBuild;
import dev.jnav.config.Trust;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.JarContainer;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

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

    private static String lookup(Workspace ws, String query) {
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.CLI);
    }

    private static String from(Workspace ws, String query) {
        String out = lookup(ws, query);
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
    void jarRebuiltOnDiskIsReadAgainInEveryWorkspace() throws IOException, InterruptedException {
        String tool = "package org.x; public class Tool {}";
        Path x = TestBuilds.jarWithSources(Files.createDirectories(dir.resolve("repo")), "x-1", Map.of(
                "org/x/Tool.java", tool, "org/x/Gone.java", "package org.x; public class Gone {}"));
        Path specs = dir.resolve("specs");
        TestBuilds.build(specs.resolve("one"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        // an MCP server: the top folder at warmup, then project_dir of the repository; both use the same jar
        Workspace top = resolved(specs);
        Workspace repo = resolved(specs.resolve("one"));

        TestBuilds.replaceJar(x, Map.of("org/x/Tool.java", tool, "org/x/Added.java", "package org.x; public class Added {}"));
        Thread.sleep(Workspace.RECHECK_MS + 200);

        // the first workspace to check notices the change; the second must re-read it too
        for (Workspace ws : new Workspace[] {top, repo}) {
            String added = lookup(ws, "org.x.Added");
            assertTrue(added.contains("Full name: org.x.Added"), ws.dir() + ": " + added);
            String gone = lookup(ws, "org.x.Gone");
            assertTrue(gone.startsWith("Nothing named 'org.x.Gone' was found"), ws.dir() + ": " + gone);
            assertTrue(gone.contains("there is no such class on the project's classpath"), ws.dir() + ": " + gone);
        }
    }

    @Test
    void jarReReadByAnotherWorkspaceMakesResultsIncompleteUntilTheNextCheck() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        TestBuilds.build(dir.resolve("one"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        Workspace ws = resolved(dir.resolve("one"));
        assertNull(ws.incompleteNote());

        TestBuilds.replaceJar(x, Map.of("org/x/Tool.java", "package org.x; public class Tool { public void more() {} }"));
        // what another workspace of the process does at its check: this one has not checked yet
        JarContainer jar = JarContainer.of(x, TestBuilds.TOOL, null);
        assertTrue(jar.refreshIfChanged());
        jar.classNames();

        String note = ws.incompleteNote();
        assertTrue(note != null && note.contains("org.x:x:1: the jar changed on disk and is being re-read; repeat the call"), note);
    }

    /** Class {@code org.<name>.C} ({@code -} in the name becomes {@code _}): the one class of build {@code name}. */
    private static String cls(String name) {
        return "org." + name.replace('-', '_') + ".C";
    }

    /** A jar of its own with {@link #cls}: jar containers are shared by the process, a shared jar would mix builds. */
    private Artifact dep(String name) throws IOException {
        String c = cls(name);
        String pkg = c.substring(0, c.lastIndexOf('.'));
        Path jar = TestBuilds.jarWithSources(Files.createDirectories(dir.resolve("repo")), name + "-1",
                Map.of(c.replace('.', '/') + ".java", "package " + pkg + "; public class C {}"));
        return TestBuilds.mainDep("org." + name + ":" + name + ":1", jar);
    }

    private static boolean found(Workspace ws, String name, Duration wait) {
        String out = Lookup.run(ws.index(wait), ws, cls(name), false, Style.CLI);
        return out.contains("Full name: " + cls(name));
    }

    private static boolean found(Workspace ws, String name) {
        return found(ws, name, Duration.ofSeconds(10));
    }

    private void cached(String name) throws IOException {
        TestBuilds.build(dir.resolve(name), dep(name));
    }

    /** A build Gradle would resolve: trusted and without a list in the cache. */
    private Path trusted(String name) throws IOException {
        Path d = Files.createDirectories(dir.resolve(name));
        Files.writeString(d.resolve("settings.gradle"), "");
        Trust.add(d);
        return d;
    }

    private static ResolvedBuild list(Path root, String key, Artifact... artifacts) {
        return new ResolvedBuild(root.toString(), key, System.currentTimeMillis(), List.of(artifacts), List.of(), null,
                List.of(), null, null);
    }

    private static ResolvedBuild failure(Path root, String key) {
        return new ResolvedBuild(root.toString(), key, System.currentTimeMillis(), List.of(), List.of(), "boom",
                List.of(), null, null);
    }

    private static void untrustAll(List<Path> dirs) throws IOException {
        for (Path d : dirs) Trust.remove(d);
    }

    @Test
    void buildsWithCachedListsAreIndexedOnce() throws IOException {
        List<String> names = List.of("b1", "b2", "b3", "b4", "b5");
        for (String n : names) cached(n);

        Workspace ws = resolved(dir);
        for (String n : names) assertTrue(found(ws, n), n);
        assertEquals(1, ws.indexBuilds());
        for (Workspace.BuildState b : ws.builds()) assertEquals(Workspace.Status.READY, b.status, b.name);
        assertNull(ws.incompleteNote());
    }

    @Test
    void untrustedBuildsWithoutListsAreIndexedOnce() throws IOException {
        for (String n : List.of("u1", "u2", "u3", "u4", "u5")) {
            Files.writeString(Files.createDirectories(dir.resolve(n)).resolve("settings.gradle"), "");
        }

        Workspace ws = resolved(dir);
        assertEquals(1, ws.indexBuilds());
        String note = ws.incompleteNote();
        for (Workspace.BuildState b : ws.builds()) {
            assertEquals(Workspace.Status.UNTRUSTED, b.status, b.name);
            assertTrue(note != null && note.contains(b.name + ": dependencies are not resolved because jnav is not allowed "
                    + "to run Gradle there. Ask the user to run: jnav trust \""), note);
        }
    }

    @Test
    void cachedUntrustedAndOutdatedBuildsAreIndexedOnce() throws IOException {
        cached("c1");
        cached("c2");
        Files.writeString(Files.createDirectories(dir.resolve("u1")).resolve("settings.gradle"), "");
        cached("s1");
        Files.writeString(dir.resolve("s1/settings.gradle"), "rootProject.name = 'changed'\n");

        Workspace ws = resolved(dir);
        assertEquals(1, ws.indexBuilds());
        Map<String, Workspace.BuildState> byName = new java.util.HashMap<>();
        for (Workspace.BuildState b : ws.builds()) byName.put(b.name, b);
        assertEquals(Workspace.Status.READY, byName.get("c1").status);
        assertEquals(Workspace.Status.READY, byName.get("c2").status);
        assertEquals(Workspace.Status.UNTRUSTED, byName.get("u1").status);
        assertEquals(Workspace.Status.READY, byName.get("s1").status);
        assertTrue(byName.get("s1").stale);
        assertTrue(found(ws, "c1"));
        assertTrue(found(ws, "c2"));
        assertTrue(found(ws, "s1"));
        String note = ws.incompleteNote();
        assertTrue(note != null && note.contains("u1: dependencies are not resolved because jnav is not allowed to run "
                + "Gradle there. Ask the user to run: jnav trust \""), note);
        assertTrue(note.contains("s1: using an outdated dependency list"), note);
    }

    /** Waits (up to 10 s) until the builds are settled, without building an index in this thread. */
    private static void awaitSettled(Workspace ws, List<String> names) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (Workspace.BuildState b : ws.builds()) {
            if (!names.contains(b.name)) continue;
            while (b.awaited && System.nanoTime() < deadline) Thread.sleep(20);
            assertFalse(b.awaited, b.name + " is still being resolved");
        }
    }

    @Test
    void cachedBuildsDoNotWaitForABuildToolAndTheToolRunsAfter() throws IOException, InterruptedException {
        List<String> fromCache = List.of("c1", "c2", "c3");
        for (String n : fromCache) cached(n);
        Artifact slowDep = dep("a-slow");
        CountDownLatch release = new CountDownLatch(1);
        // first in discovery order: one task per build would make the builds from the cache wait behind its tool run
        Path slow = dir.resolve("a-slow");
        Workspace ws = null;
        try {
            trusted("a-slow");
            ws = new Workspace(dir, false, (root, key, work) -> {
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return list(root.dir(), key, slowDep);
            });
            ws.start();
            awaitSettled(ws, fromCache);
            assertEquals(1, ws.indexBuilds());
            for (String n : fromCache) assertTrue(found(ws, n, Duration.ZERO), n);
            String note = ws.incompleteNote();
            assertTrue(note != null && note.contains("a-slow: dependencies are still being resolved by Gradle"), note);
            for (String n : fromCache) assertFalse(note.contains(n + ":"), note);

            release.countDown();
            assertTrue(found(ws, "a-slow"));
            assertNull(ws.incompleteNote());
            assertEquals(2, ws.indexBuilds());
        } finally {
            release.countDown();
            if (ws != null) ws.index(Duration.ofSeconds(10)); // let the resolver finish before the temp dir goes away
            untrustAll(List.of(slow));
        }
    }

    @Test
    void failedBuildToolWithoutAListDoesNotRebuildTheIndex() throws IOException {
        cached("c1");
        List<Path> failing = new ArrayList<>();
        try {
            for (String n : List.of("f1", "f2", "f3")) failing.add(trusted(n));
            Workspace ws = new Workspace(dir, false, (root, key, work) -> failure(root.dir(), key));
            assertTrue(found(ws, "c1"));
            for (Workspace.BuildState b : ws.builds()) {
                if (b.name.startsWith("f")) assertEquals(Workspace.Status.FAILED, b.status, b.name);
            }
            assertEquals(1, ws.indexBuilds());
        } finally {
            untrustAll(failing);
        }
    }

    @Test
    void anExceptionInOneBuildDoesNotHoldTheOthers() throws IOException {
        cached("c1");
        cached("c2");
        Path bad = dir.resolve("bad");
        try {
            trusted("bad");
            Workspace ws = new Workspace(dir, false, (root, key, work) -> {
                throw new IllegalStateException("boom");
            });
            long t0 = System.nanoTime();
            ws.index(Duration.ofSeconds(10));
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "index() waited for a failed build");

            assertTrue(found(ws, "c1"));
            assertTrue(found(ws, "c2"));
            for (Workspace.BuildState b : ws.builds()) assertFalse(b.awaited, b.name);
            Workspace.BuildState failed = ws.builds().stream().filter(b -> b.name.equals("bad")).findFirst().orElseThrow();
            assertEquals(Workspace.Status.FAILED, failed.status);
            assertTrue(failed.message.contains("internal error"), failed.message);
        } finally {
            untrustAll(List.of(bad));
        }
    }

    @Test
    void callsAtTheSameTimeBeforeAnyIndexBuildItOnce() throws Exception {
        for (String n : List.of("c1", "c2", "c3")) cached(n);
        Workspace ws = new Workspace(dir, false);
        int threads = 4;
        CyclicBarrier together = new CyclicBarrier(threads);
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        List<Thread> callers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    together.await(10, TimeUnit.SECONDS);
                    ws.index(Duration.ZERO);
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            t.start();
            callers.add(t);
        }
        for (Thread t : callers) {
            t.join(30_000);
            assertFalse(t.isAlive());
        }
        assertEquals(List.of(), failures);
        ws.index(Duration.ofSeconds(10));
        assertTrue(ws.indexBuilds() <= 2, "index built " + ws.indexBuilds() + " times");
    }

    /**
     * Smoke test of the invariant: mostly the index is built here before anything is resolved, so every build is in
     * the note. The case "settled but not in the index" is covered by the build-tool test above.
     */
    @Test
    void anAnswerWithoutWaitingNamesEveryBuildNotInTheIndex() throws IOException {
        for (String n : List.of("c1", "c2", "c3")) cached(n);

        Workspace ws = new Workspace(dir, false);
        ClassIndex ix = ws.index(Duration.ZERO);
        String note = ws.incompleteNote();
        for (String n : List.of("c1", "c2", "c3")) {
            boolean inIndex = ix.has(cls(n));
            assertTrue(inIndex || note != null && note.contains(n + ":"), n + " is neither in the index nor in the note: " + note);
        }
        ws.index(Duration.ofSeconds(10)); // the resolution reads the jars: let it end before they are deleted (Windows)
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
