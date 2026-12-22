package dev.jnav.workspace;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.build.BuildInputs;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.ClasspathCache;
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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
        TestBuilds.settingsGradle(a, "rootProject.name = 'a2'\n");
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
        TestBuilds.settingsGradle(d, "");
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
            TestBuilds.settingsGradle(Files.createDirectories(dir.resolve(n)), "");
        }

        Workspace ws = resolved(dir);
        assertEquals(1, ws.indexBuilds());
        String note = ws.incompleteNote();
        for (Workspace.BuildState b : ws.builds()) {
            assertEquals(Workspace.Status.UNTRUSTED, b.status, b.name);
            assertTrue(note != null && note.contains(b.name + ": dependencies are not resolved because jnav is not allowed "
                    + "to run Gradle there. Ask the user to run in a terminal: jnav init \""), note);
        }
    }

    @Test
    void cachedUntrustedAndOutdatedBuildsAreIndexedOnce() throws IOException {
        cached("c1");
        cached("c2");
        TestBuilds.settingsGradle(Files.createDirectories(dir.resolve("u1")), "");
        cached("s1");
        TestBuilds.settingsGradle(dir.resolve("s1"), "rootProject.name = 'changed'\n");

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
                + "Gradle there. Ask the user to run in a terminal: jnav init \""), note);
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
    void awaitAllDoesNotRunAnOldFailureAgain() throws IOException {
        Path f = trusted("f");
        AtomicInteger runs = new AtomicInteger();
        try {
            Workspace ws = new Workspace(f, false, (root, key, work) -> {
                runs.incrementAndGet();
                return failure(root.dir(), key);
            });
            ws.awaitAll(() -> {
                // as if another build had kept the resolver busy for an hour since this one failed
                Workspace.BuildState b = only(ws);
                if (b.settled()) {
                    b.startedAt -= 3_600_000;
                    ws.forgetLastCheck();
                }
            });
            assertFalse(only(ws).queued);
            assertEquals(1, runs.get());
        } finally {
            Trust.remove(f);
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
        TestBuilds.settingsGradle(dir, "");
        Workspace ws = resolved(dir);
        assertEquals(Workspace.Status.UNTRUSTED, ws.builds().get(0).status);
        String note = ws.incompleteNote();
        assertTrue(note.contains("not allowed to run Gradle there. Ask the user to run in a terminal: jnav init \"" + dir.toAbsolutePath() + "\""), note);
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
        TestBuilds.settingsGradle(dir, "rootProject.name = 'changed'\n");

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

    // ---- one list for every copy of a build -------------------------------------------------------------

    /** A copy of a build at {@code where}: the same build files as every other copy made with {@code files}. */
    private Path copy(String where, String files) throws IOException {
        Path d = Files.createDirectories(dir.resolve(where));
        Files.writeString(d.resolve("settings.gradle"), files);
        return d;
    }

    private static String uniqueBuildFiles() {
        return "rootProject.name = 'app' // " + UUID.randomUUID() + "\n";
    }

    private static Workspace.BuildState only(Workspace ws) {
        assertEquals(1, ws.builds().size());
        return ws.builds().get(0);
    }

    @Test
    void aCopyOfAResolvedBuildGetsItsListWithoutRunningTheBuildTool() throws IOException {
        String files = uniqueBuildFiles();
        Path a = copy("p1/app", files);
        Path b = copy("p2/app", files);
        Artifact d = dep("sh1");
        AtomicInteger runs = new AtomicInteger();
        Workspace.ToolRunner tool = (root, key, work) -> {
            runs.incrementAndGet();
            return list(root.dir(), key, d);
        };
        try {
            Trust.add(a);
            assertTrue(found(new Workspace(a, false, tool), "sh1"));
        } finally {
            untrustAll(List.of(a));
        }

        Workspace wb = new Workspace(b, false, tool); // not trusted: nothing may run there
        assertTrue(found(wb, "sh1"));
        Workspace.BuildState sb = only(wb);
        assertEquals(Workspace.Status.READY, sb.status);
        assertFalse(sb.stale);
        assertEquals(1, runs.get());
        assertEquals(sb.root.dir().toString(), sb.result.root());
        ResolvedBuild last = ClasspathCache.loadLast(sb.root);
        assertTrue(last != null && last.root().equals(sb.root.dir().toString()), String.valueOf(last));
    }

    /** The settings name an included build in a way that looks like a module: the run shows it. The first answer is of the right build. */
    @Test
    void aFolderThatTheBuildAboveDoesNotHaveIsResolvedAlone() throws IOException {
        Path app = copy("p/app", "listOf(\"it\").forEach { includeBuild(it) } // " + UUID.randomUUID());
        Path it = copy("p/app/it", uniqueBuildFiles());
        Artifact d = dep("alone1");
        List<Path> runs = new ArrayList<>();
        Workspace.ToolRunner tool = (root, key, work) -> {
            runs.add(root.dir());
            ResolvedBuild b = root.dir().equals(it) ? list(root.dir(), key, d) : list(root.dir(), key);
            return new ResolvedBuild(b.root(), b.key(), b.timestamp(), b.artifacts(), b.failures(), b.error(), b.notes(), b.javaRelease(),
                    b.hint(), null, false, List.of(new ResolvedBuild.Module("", null, false)), List.of());
        };
        try {
            Trust.add(app);
            Workspace ws = new Workspace(it, false, tool);
            ws.index(Duration.ofSeconds(10));
            assertEquals(List.of(app, it), runs);
            assertEquals(it, only(ws).root.dir());
            assertTrue(found(ws, "alone1"));
        } finally {
            untrustAll(List.of(app));
        }
    }

    @Test
    void twoCopiesStartingTogetherRunTheBuildToolOnce() throws Exception {
        String files = uniqueBuildFiles();
        Path a = copy("p1/app", files);
        Path b = copy("p2/app", files);
        Artifact d = dep("sh2");
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Workspace.ToolRunner tool = (root, key, work) -> {
            runs.incrementAndGet();
            entered.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return list(root.dir(), key, d);
        };
        Workspace wa = null;
        Workspace wb = null;
        try {
            Trust.add(a);
            Trust.add(b);
            wa = new Workspace(a, false, tool);
            wa.start();
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            wb = new Workspace(b, false, tool);
            wb.start();
            Workspace.BuildState sb = only(wb);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (sb.status != Workspace.Status.RESOLVING && System.nanoTime() < deadline) Thread.sleep(10);
            Thread.sleep(300); // let it reach the lock the first copy holds
            release.countDown();

            assertTrue(found(wa, "sh2"));
            assertTrue(found(wb, "sh2"));
            assertEquals(1, runs.get());
            assertEquals(sb.root.dir().toString(), sb.result.root());
        } finally {
            release.countDown();
            if (wa != null) wa.index(Duration.ofSeconds(10));
            if (wb != null) wb.index(Duration.ofSeconds(10));
            untrustAll(List.of(a, b));
        }
    }

    @Test
    void anUntrustedCopyPicksUpTheListOnceAnotherCopyHasResolved() throws Exception {
        String files = uniqueBuildFiles();
        Path a = copy("p1/app", files);
        Path b = copy("p2/app", files);
        Artifact d = dep("sh3");
        Workspace wb = new Workspace(b, false, (root, key, work) -> {
            throw new AssertionError("must not run in an untrusted directory");
        });
        wb.index(Duration.ofSeconds(10));
        assertEquals(Workspace.Status.UNTRUSTED, only(wb).status);

        // another agent resolves the first copy meanwhile
        BuildRoot ra = new BuildRoot(a, BuildRoot.Kind.GRADLE);
        ClasspathCache.store(ra, list(a, BuildInputs.key(ra), d));
        Thread.sleep(Workspace.RECHECK_MS + 100);

        assertTrue(found(wb, "sh3"));
        assertEquals(Workspace.Status.READY, only(wb).status);
    }

    @Test
    void aCopyKeepsTheSharedListAsItsLastOneWhenItsBuildFilesChange() throws Exception {
        String files = uniqueBuildFiles();
        Path a = copy("p1/app", files);
        Path b = copy("p2/app", files);
        Artifact d = dep("sh4");
        BuildRoot ra = new BuildRoot(a, BuildRoot.Kind.GRADLE);
        ClasspathCache.store(ra, list(a, BuildInputs.key(ra), d));
        Workspace wb = new Workspace(b, false, (root, key, work) -> {
            throw new AssertionError("must not run in an untrusted directory");
        });
        assertTrue(found(wb, "sh4"));

        Files.writeString(b.resolve("settings.gradle"), files + "include 'more'\n");
        Thread.sleep(Workspace.RECHECK_MS + 100);

        assertTrue(found(wb, "sh4"));
        Workspace.BuildState sb = only(wb);
        assertEquals(Workspace.Status.READY, sb.status);
        assertTrue(sb.stale);
        String note = wb.incompleteNote();
        assertTrue(note != null && note.contains("using an outdated dependency list"), note);
    }

    // ---- builds that appear or disappear while the server runs ----

    /** The next call looks for builds again, as it does two seconds after the last one. */
    private static Workspace later(Workspace ws) {
        ws.forgetLastCheck();
        return ws;
    }

    private static List<String> names(Workspace ws) {
        return ws.builds().stream().map(b -> b.name).toList();
    }

    @Test
    void aBuildAddedToTheFolderIsFound() throws IOException {
        cached("a");
        Workspace ws = resolved(dir);
        assertFalse(found(ws, "b"));

        cached("b"); // an agent cloned a repository
        assertTrue(found(later(ws), "b"));
        assertTrue(found(ws, "a"));
        assertNull(ws.incompleteNote());
    }

    @Test
    void aBuildCreatedInAFolderWithoutBuildsIsFound() throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Workspace ws = resolved(project);
        assertTrue(ws.incompleteNote().contains("no Gradle or Maven build found in"), ws.incompleteNote());

        TestBuilds.build(project, dep("fresh"));
        assertTrue(found(later(ws), "fresh"));
        assertNull(ws.incompleteNote());
    }

    @Test
    void anAddedBuildThatMayNotRunIsNamedInAnswers() throws IOException {
        cached("a");
        Workspace ws = resolved(dir);

        Path u = Files.createDirectories(dir.resolve("u"));
        TestBuilds.settingsGradle(u, "");
        Path own = Files.createDirectories(u.resolve("src/main/java/com/own")).resolve("Mine.java");
        Files.writeString(own, "package com.own; class Mine {}");

        String out = lookup(later(ws), "org.u.C");
        assertTrue(out.startsWith("Nothing named 'org.u.C' was found"), out);
        assertTrue(out.contains("u: dependencies are not resolved because jnav is not allowed to run Gradle there. "
                + "Ask the user to run in a terminal: jnav init \"" + u), out);
        // without a dependency list its own classes are known all the same
        assertTrue(lookup(ws, "com.own.Mine").contains("is a class of this project, not a library"), lookup(ws, "com.own.Mine"));
    }

    @Test
    void theBuildToolRunsOnlyForTheAddedBuild() throws IOException {
        Artifact addedDep = dep("added");
        Path first = trusted("first");
        Path added = dir.resolve("added");
        List<String> runs = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch release = new CountDownLatch(1);
        Workspace ws = new Workspace(dir, false, (root, key, work) -> {
            runs.add(root.dir().getFileName().toString());
            if (!root.dir().equals(added)) return failure(root.dir(), key);
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return list(root.dir(), key, addedDep);
        });
        try {
            ws.index(Duration.ofSeconds(10));
            trusted("added");

            assertFalse(found(later(ws), "added", Duration.ZERO));
            String note = ws.incompleteNote();
            assertTrue(note.contains("added: dependencies are still being resolved by Gradle"), note);
            release.countDown();
            assertTrue(found(ws, "added"));
            assertEquals(List.of("first", "added"), runs);
        } finally {
            release.countDown();
            ws.index(Duration.ofSeconds(10)); // let the resolver finish before the temp dir goes away
            untrustAll(List.of(first, added));
        }
    }

    /** One check that does not find a build may have come in the middle of a git checkout: the second one decides. */
    @Test
    void aDeletedBuildIsNoLongerSearched() throws IOException {
        cached("a");
        cached("b");
        Workspace ws = resolved(dir);

        Files.delete(dir.resolve("b/settings.gradle"));
        assertTrue(found(later(ws), "b"));
        assertTrue(ws.incompleteNote().contains("b: the last search for builds did not find it"), ws.incompleteNote());
        assertFalse(found(later(ws), "b"));
        assertNull(ws.incompleteNote());
        assertTrue(found(ws, "a"));
    }

    @Test
    void aBuildFileGoneForAMomentChangesNothing() throws IOException {
        Path project = modules("project");
        AtomicInteger runs = new AtomicInteger();
        Trust.add(project);
        try {
            Workspace ws = new Workspace(project, false, (root, key, work) -> {
                runs.incrementAndGet();
                return failure(root.dir(), key);
            });
            assertTrue(found(ws, "project"));
            List<Workspace.BuildState> builds = ws.builds();

            Path pom = project.resolve("pom.xml");
            String content = Files.readString(pom);
            Files.delete(pom);
            assertTrue(found(later(ws), "project"), "its modules look like builds of their own now");
            Files.writeString(pom, content);
            assertTrue(found(later(ws), "project"));
            assertEquals(builds, ws.builds());
            assertNull(ws.incompleteNote());
            assertEquals(0, runs.get());
        } finally {
            Trust.remove(project);
        }
    }

    /** As on a network share that is away: the search does not find the build, but nothing says that it was deleted. */
    @Test
    void aBuildThatIsNotCertainlyGoneIsKept() throws IOException {
        cached("a");
        Workspace ws = resolved(dir);

        Path settings = dir.resolve("a/settings.gradle");
        String content = Files.readString(settings);
        Files.delete(settings);
        Files.createDirectory(settings); // neither a build file nor absent, on every system
        for (int i = 0; i < 3; i++) assertTrue(found(later(ws), "a"));
        assertTrue(ws.incompleteNote().contains("a: the last search for builds did not find it"), ws.incompleteNote());

        Files.delete(settings);
        Files.writeString(settings, content);
        assertTrue(found(later(ws), "a"));
        assertNull(ws.incompleteNote());
    }

    @Test
    void aBuildCreatedBelowAFolderOfAnotherBuildIsSearchedInstead() throws IOException {
        TestBuilds.build(dir.resolve("around"), dep("around"));
        Path docs = Files.createDirectories(dir.resolve("around/docs"));
        Workspace ws = resolved(docs);
        assertTrue(found(ws, "around"));

        TestBuilds.build(docs.resolve("sample"), dep("sample"));
        later(ws).index(Duration.ofSeconds(10));
        assertTrue(found(later(ws), "sample"));
        assertEquals(List.of("sample"), names(ws)); // as after a restart
        assertNull(ws.incompleteNote());
    }

    @Test
    void aBuildFileAboveTheModulesMakesThemOneBuild() throws IOException {
        Path project = dir.resolve("project");
        TestBuilds.build(project.resolve("m1"), dep("m1"));
        TestBuilds.build(project.resolve("m2"), dep("m2"));
        Workspace ws = resolved(project);
        assertEquals(List.of("m1", "m2"), names(ws));

        TestBuilds.build(project, dep("whole"));
        assertTrue(found(later(ws), "whole"));
        assertFalse(found(later(ws), "m1"));
        assertEquals(List.of("project"), names(ws));
        assertNull(ws.incompleteNote());
    }

    @Test
    void aBuildThatMovesFromGradleToMavenIsAMavenBuild() throws IOException {
        cached("a");
        Workspace ws = resolved(dir);
        assertEquals(BuildRoot.Kind.GRADLE, only(ws).root.kind());

        Files.delete(dir.resolve("a/settings.gradle"));
        Files.writeString(dir.resolve("a/pom.xml"), "<project/>\n");
        TestBuilds.build(dir.resolve("a"), dep("maven"));
        later(ws).index(Duration.ofSeconds(10));
        assertTrue(found(later(ws), "maven"));
        assertEquals(BuildRoot.Kind.MAVEN, only(ws).root.kind());
        assertNull(ws.incompleteNote());
    }

    @Test
    void aBuildDeletedWhileItWaitsForTheResolverIsNotRun() throws Exception {
        Path slow = trusted("a-slow");
        Path gone = trusted("gone");
        List<String> runs = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch release = new CountDownLatch(1);
        Workspace ws = new Workspace(dir, false, (root, key, work) -> {
            runs.add(root.dir().getFileName().toString());
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return failure(root.dir(), key);
        });
        try {
            ws.start();
            while (runs.isEmpty()) Thread.sleep(20);
            Files.delete(gone.resolve("settings.gradle"));
            later(ws).index(Duration.ZERO);
            later(ws).index(Duration.ZERO);
            assertEquals(List.of("a-slow"), names(ws));
            release.countDown();
            ws.index(Duration.ofSeconds(10));
            cached("last"); // resolved after everything queued before it
            assertTrue(found(later(ws), "last"));
            assertEquals(List.of("a-slow"), runs);
        } finally {
            release.countDown();
            untrustAll(List.of(slow, gone));
        }
    }

    @Test
    void anAnswerFromAnIndexReplacedMeanwhileSaysSo() throws IOException {
        cached("a");
        Workspace ws = resolved(dir);
        ClassIndex old = ws.index(Duration.ZERO);
        assertNull(ws.incompleteNote(old));

        cached("b");
        assertTrue(found(later(ws), "b"));
        String out = Lookup.run(old, ws, cls("b"), false, Style.CLI);
        assertTrue(out.contains("the dependencies changed during this call; repeat it"), out);
    }

    @Test
    void aCheckThatFindsTheSameBuildsChangesNothing() throws IOException {
        cached("a");
        Path f = trusted("f");
        AtomicInteger runs = new AtomicInteger();
        try {
            Workspace ws = new Workspace(dir, false, (root, key, work) -> {
                runs.incrementAndGet();
                return failure(root.dir(), key);
            });
            ClassIndex before = ws.index(Duration.ofSeconds(10));
            List<Workspace.BuildState> builds = List.copyOf(ws.builds());

            assertSame(before, later(ws).index(Duration.ofSeconds(10)));
            assertEquals(builds, ws.builds());
            assertEquals(1, ws.indexBuilds());
            assertEquals(1, runs.get(), "a failed build must not run again at every check");
        } finally {
            Trust.remove(f);
        }
    }

    // ---- one index for the module directories of a build ----

    /** A Maven build with modules m1 and m2 whose only dependency is the jar of {@code name}. */
    private Path modules(String name) throws IOException {
        Path project = dir.resolve(name);
        for (String p : List.of("", "m1", "m2")) {
            Files.writeString(Files.createDirectories(project.resolve(p)).resolve("pom.xml"),
                    p.isEmpty() ? "<project><modules><module>m1</module><module>m2</module></modules></project>\n" : "<project/>\n");
        }
        TestBuilds.build(project, dep(name));
        return project;
    }

    @Test
    void moduleDirectoriesOfABuildShareItsIndex() throws Exception {
        Path project = modules("shared");
        ClassIndex whole = resolved(project).index(Duration.ZERO);
        assertSame(whole, resolved(project.resolve("m1")).index(Duration.ZERO));

        // calls for several modules usually arrive together
        Path other = modules("together");
        CyclicBarrier together = new CyclicBarrier(3);
        List<CompletableFuture<ClassIndex>> calls = new ArrayList<>();
        for (String p : List.of("", "m1", "m2")) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                try {
                    together.await(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return new Workspace(other.resolve(p), false).index(Duration.ofSeconds(10));
            }, r -> new Thread(r).start()));
        }
        assertSame(calls.get(0).get(), calls.get(1).get());
        assertSame(calls.get(0).get(), calls.get(2).get());
        assertNotSame(whole, calls.get(0).get());
    }

    /** Answers name the build: "a" in its own directory is "repositories/a" in the folder above. */
    @Test
    void aBuildUnderAnotherNameHasItsOwnIndex() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        TestBuilds.build(dir.resolve("repositories/a"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        assertEquals("From: org.x:x:1 (build: repositories/a)", from(resolved(dir), "org.x.Tool"));
        assertEquals("From: org.x:x:1 (build: a)", from(resolved(dir.resolve("repositories/a")), "org.x.Tool"));
    }

    @Test
    void aJarChangedOnDiskGivesAllModulesANewIndex() throws IOException {
        String tool = "package org.x; public class Tool {}";
        Path x = TestBuilds.jarWithSources(Files.createDirectories(dir.resolve("repo")), "x-1", Map.of(
                "org/x/Tool.java", tool, "org/x/Gone.java", "package org.x; public class Gone {}"));
        Path project = modules("changing");
        TestBuilds.build(project, TestBuilds.mainDep(TestBuilds.TOOL, x));
        Workspace m1 = resolved(project.resolve("m1"));
        Workspace m2 = resolved(project.resolve("m2"));
        ClassIndex old = m1.index(Duration.ZERO);
        assertSame(old, m2.index(Duration.ZERO));

        TestBuilds.replaceJar(x, Map.of("org/x/Tool.java", tool, "org/x/Added.java", "package org.x; public class Added {}"));
        for (Workspace ws : List.of(m1, m2)) {
            assertTrue(lookup(later(ws), "org.x.Added").contains("Full name: org.x.Added"));
            assertTrue(lookup(ws, "org.x.Gone").startsWith("Nothing named 'org.x.Gone' was found"));
        }
        assertNotSame(old, m1.index(Duration.ZERO));
        assertSame(m1.index(Duration.ZERO), m2.index(Duration.ZERO));
    }

    // ---- jars the build names by file ----

    private static final String SECRET = "package org.corp; public class Secret { public int answer() { return 42; } }";

    private Path secretJar(Path jar) throws IOException {
        Path built = TestBuilds.jar(Files.createTempDirectory(dir, "jar"), "secret", Map.of("org/corp/Secret.java", SECRET));
        Files.createDirectories(jar.getParent());
        return Files.copy(built, jar);
    }

    @Test
    void aJarNamedByFileIsSearchedAndNamedByItsPath() throws IOException {
        Path build = dir.resolve("app");
        TestBuilds.build(build, TestBuilds.localJar("libs/secret.jar", secretJar(build.resolve("libs/secret.jar"))));
        Workspace ws = resolved(build);
        assertEquals("From: libs/secret.jar (build: app)", from(ws, "Secret"));
        assertNull(ws.incompleteNote());
    }

    @Test
    void aMissingJarMakesANegativeAnswerIncompleteUntilItAppears() throws IOException {
        Path build = dir.resolve("app");
        Path jar = build.resolve("build/gen/secret.jar");
        TestBuilds.build(build, TestBuilds.localJar("build/gen/secret.jar", jar));
        Workspace ws = resolved(build); // not trusted: no build tool can run
        String out = lookup(ws, "org.corp.Secret");
        assertTrue(out.startsWith("Nothing named 'org.corp.Secret' was found"), out);
        assertTrue(out.contains("results may be incomplete"), out);
        assertTrue(out.contains("app: ") && out.contains("build/gen/secret.jar"), out);
        assertFalse(out.contains("there is no such class on the project's classpath"), out);

        secretJar(jar);
        ws.forgetLastCheck();
        assertEquals("From: build/gen/secret.jar (build: app)", from(ws, "Secret"));
        assertNull(ws.incompleteNote());

        ZipsAccess.closeAll();
        Files.delete(jar); // gradle clean
        ws.forgetLastCheck();
        out = lookup(ws, "org.corp.Secret");
        assertTrue(out.startsWith("Nothing named") && out.contains("build/gen/secret.jar"), out);
    }

    /** A dead reference of a tool configuration says nothing about the code an agent writes. */
    @Test
    void aMissingJarOutsideTheClasspathsDoesNotMakeAnswersIncomplete() throws IOException {
        Path build = dir.resolve("app");
        TestBuilds.build(build, new Artifact("tools/agent.jar", build.resolve("tools/agent.jar").toString(), null,
                Artifact.OTHER, "agent", true));
        assertNull(resolved(build).incompleteNote());
    }

    /** Calls go on with the old index while a new one is built: none of them may take "no jar yet" for "no such class". */
    @Test
    void noCallGetsADefinitiveNotFoundWhileTheMissingJarAppears() throws Exception {
        Path build = dir.resolve("app");
        Path jar = build.resolve("libs/secret.jar");
        TestBuilds.build(build, TestBuilds.localJar("libs/secret.jar", jar));
        Workspace ws = resolved(build);
        secretJar(jar);
        ws.forgetLastCheck();
        Runnable askUntilFound = () -> {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String out;
            do {
                out = lookup(ws, "org.corp.Secret");
                assertTrue(out.contains("Full name: org.corp.Secret") || out.contains("results may be incomplete"), out);
            } while (out.startsWith("Nothing named") && System.nanoTime() < end);
            assertTrue(out.contains("Full name: org.corp.Secret"), out);
        };
        CompletableFuture<Void> other = CompletableFuture.runAsync(askUntilFound);
        askUntilFound.run();
        other.get();
    }

    /** {@code files(tasks.named("fatJar"))}: what the build packed of its own code may be older than the sources. */
    @Test
    void classesOfTheProjectInsideAJarNamedByFileAreAnsweredWithTheSource() throws IOException {
        Path build = dir.resolve("app");
        Path source = build.resolve("src/main/java/org/corp/Secret.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, SECRET);
        Path fat = TestBuilds.jar(Files.createDirectories(build.resolve("out-jar")), "fat", Map.of("org/corp/Secret.java", SECRET,
                "org/other/Lib.java", "package org.other; public class Lib {}"));
        TestBuilds.build(build, TestBuilds.localJar("out-jar/fat.jar", fat));
        Workspace ws = resolved(build);
        String out = lookup(ws, "Secret");
        assertFalse(out.contains("From: "), out);
        assertTrue(out.contains("src/main/java/org/corp/Secret.java"), out);
        assertEquals("From: out-jar/fat.jar (build: app)", from(ws, "Lib"));
    }
}
