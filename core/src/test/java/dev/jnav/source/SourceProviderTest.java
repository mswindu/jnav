package dev.jnav.source;

import dev.jnav.TestBuilds;
import dev.jnav.index.ClassRef;
import dev.jnav.index.JarContainer;
import dev.jnav.index.ZipsAccess;
import dev.jnav.util.Deadline;
import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Decompilation within the budget of a call: waits, runs shared by calls, results kept after the call. */
class SourceProviderTest {
    @TempDir
    Path dir;

    @AfterEach
    void cleanUp() throws InterruptedException {
        DecompilerAccess.reset();
        ZipsAccess.closeAll();
    }

    /** Class {@code org.d.<name>} in a jar of its own without sources: only decompilation gives its code. */
    private ClassRef classWithoutSources(String name) throws IOException {
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo-" + name)), name.toLowerCase() + "-1",
                Map.of("org/d/" + name + ".java", "package org.d; public class " + name + " {}"));
        return new ClassRef("org.d." + name, JarContainer.of(jar, "org.d:" + name.toLowerCase() + ":1", null));
    }

    private static SourceProvider.Found within(Duration budget, ClassRef ref) {
        return Deadline.call(System.nanoTime() + budget.toNanos(), () -> SourceProvider.find(ref));
    }

    private static double seconds(Supplier<?> action) {
        long t0 = System.nanoTime();
        action.get();
        return (System.nanoTime() - t0) / 1e9;
    }

    private static String slowly(long millis, String text) throws InterruptedException {
        Thread.sleep(millis);
        return text;
    }

    /** Starts threads, waits for them, fails on anything they threw (instead of losing it to the uncaught handler). */
    private static void runAll(List<Runnable> actions) throws InterruptedException {
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (Runnable a : actions) {
            Thread t = new Thread(() -> {
                try {
                    a.run();
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            t.start();
            threads.add(t);
        }
        for (Thread t : threads) {
            t.join(30_000);
            assertFalse(t.isAlive(), "a thread did not finish");
        }
        assertEquals(List.of(), failures);
    }

    /** Waits until no decompilation runs (each holds a permit until it ends, after storing its result). */
    private static void awaitIdle() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (Decompiler.freePermits() < Decompiler.MAX_RUNNING && System.nanoTime() < deadline) Thread.sleep(10);
    }

    /** Waits until the class is available without waiting for a decompilation (at most 10 s). */
    private static SourceProvider.Found awaitText(ClassRef ref) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        SourceProvider.Found f;
        while ((f = within(Duration.ZERO, ref)).status() != SourceProvider.Status.TEXT && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        return f;
    }

    @Test
    void aDecompilationLongerThanTheCallIsKeptForTheNextCall() throws Exception {
        ClassRef ref = classWithoutSources("Late");
        AtomicInteger runs = new AtomicInteger();
        DecompilerAccess.use((jar, top) -> {
            runs.incrementAndGet();
            return slowly(1500, "public class Late { /* decompiled */ }");
        });

        SourceProvider.Found[] first = new SourceProvider.Found[1];
        double took = seconds(() -> first[0] = within(Duration.ofMillis(300), ref));
        assertEquals(SourceProvider.Status.DECOMPILING, first[0].status());
        assertTrue(took < 0.8, "the call waited " + took + " s");

        SourceProvider.Found later = awaitText(ref);
        assertEquals(SourceProvider.Status.TEXT, later.status());
        assertTrue(later.text().text.contains("/* decompiled */"), later.text().text);
        assertEquals(1, runs.get());
        // the directory of this jar version only: the cache dir outlives test runs
        Path stored = Dirs.cacheDir().resolve("decompiled").resolve(Hashing.of(ref.container().cacheId(), Decompiler.NAME));
        try (Stream<Path> files = Files.list(stored)) {
            Path file = files.filter(f -> f.getFileName().toString().startsWith("org.d.Late-")).findFirst().orElseThrow();
            assertTrue(Files.readString(file).contains("/* decompiled */"), file.toString());
        }
    }

    @Test
    void callsForTheSameClassShareOneRun() throws Exception {
        ClassRef ref = classWithoutSources("Shared");
        AtomicInteger runs = new AtomicInteger();
        DecompilerAccess.use((jar, top) -> {
            runs.incrementAndGet();
            return slowly(1000, "public class Shared {}");
        });
        CyclicBarrier together = new CyclicBarrier(2);
        List<SourceProvider.Found> results = Collections.synchronizedList(new ArrayList<>());
        Runnable caller = () -> {
            try {
                together.await(10, TimeUnit.SECONDS);
                results.add(SourceProvider.find(ref));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        runAll(List.of(caller, caller));

        assertEquals(2, results.size());
        for (SourceProvider.Found f : results) assertEquals(SourceProvider.Status.TEXT, f.status());
        assertEquals(1, runs.get());
    }

    @Test
    void withoutADeadlineTheCallWaitsForTheResult() throws Exception {
        ClassRef ref = classWithoutSources("Cli");
        DecompilerAccess.use((jar, top) -> slowly(1000, "public class Cli {}"));
        assertEquals(SourceProvider.Status.TEXT, SourceProvider.find(ref).status());
    }

    @Test
    void aBusyDecompilerIsSaidSoWithinTheBudget() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        DecompilerAccess.use((jar, top) -> {
            runs.incrementAndGet();
            release.await(20, TimeUnit.SECONDS);
            return "public class X {}";
        });
        try {
            for (String n : List.of("Busy1", "Busy2")) {
                assertEquals(SourceProvider.Status.DECOMPILING, within(Duration.ZERO, classWithoutSources(n)).status());
            }
            ClassRef third = classWithoutSources("Third");
            SourceProvider.Found[] f = new SourceProvider.Found[1];
            double took = seconds(() -> f[0] = within(Duration.ofMillis(300), third));
            assertEquals(SourceProvider.Status.BUSY, f[0].status());
            assertTrue(took < 0.8, "the call waited " + took + " s");
            // the two runs may still be starting on their threads: none of them is for the third class
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (runs.get() < Decompiler.MAX_RUNNING && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(Decompiler.MAX_RUNNING, runs.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aDecompilerFreedWhileWaitingTakesTheCall() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        DecompilerAccess.use((jar, top) -> {
            if (!top.endsWith("Waiting")) release.await(20, TimeUnit.SECONDS);
            return "public class W {}";
        });
        try {
            for (String n : List.of("Hold1", "Hold2")) {
                assertEquals(SourceProvider.Status.DECOMPILING, within(Duration.ZERO, classWithoutSources(n)).status());
            }
            assertEquals(0, Decompiler.freePermits());
            ClassRef waiting = classWithoutSources("Waiting");
            Thread releaser = new Thread(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ignored) {
                    // released below anyway
                }
                release.countDown();
            });
            releaser.start();
            assertEquals(SourceProvider.Status.TEXT, within(Duration.ofSeconds(5), waiting).status());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aFailedDecompilationIsNotStuck() throws Exception {
        ClassRef ref = classWithoutSources("Broken");
        AtomicInteger runs = new AtomicInteger();
        DecompilerAccess.use((jar, top) -> {
            if (runs.incrementAndGet() == 1) throw new IllegalStateException("broken class");
            throw new StackOverflowError();
        });
        assertEquals(SourceProvider.Status.NONE, within(Duration.ofSeconds(5), ref).status());
        awaitIdle();
        assertEquals(SourceProvider.Status.NONE, within(Duration.ofSeconds(5), ref).status());
        assertEquals(2, runs.get());
    }

    @Test
    void eachJarVersionGetsItsOwnDecompilation() throws Exception {
        String src = "package org.d; public class Same {}";
        Path v1 = TestBuilds.jar(Files.createDirectories(dir.resolve("v1")), "same-1", Map.of("org/d/Same.java", src));
        Path v2 = TestBuilds.jar(Files.createDirectories(dir.resolve("v2")), "same-2", Map.of("org/d/Same.java", src));
        ClassRef one = new ClassRef("org.d.Same", JarContainer.of(v1, "org.d:same:1", null));
        ClassRef two = new ClassRef("org.d.Same", JarContainer.of(v2, "org.d:same:2", null));
        AtomicInteger runs = new AtomicInteger();
        DecompilerAccess.use((jar, top) -> {
            runs.incrementAndGet();
            return slowly(300, "// from " + jar);
        });
        SourceProvider.Found[] found = new SourceProvider.Found[2];
        runAll(List.of(() -> found[0] = SourceProvider.find(one), () -> found[1] = SourceProvider.find(two)));

        assertTrue(found[0].text().text.contains("from org.d:same:1"), found[0].text().text);
        assertTrue(found[1].text().text.contains("from org.d:same:2"), found[1].text().text);
        assertEquals(2, runs.get());
    }

    @Test
    void vineflowerDecompilesTwoClassesAtTheSameTime() throws Exception {
        ClassRef a = classWithoutSources("Alpha");
        ClassRef b = classWithoutSources("Beta");
        SourceProvider.Found[] found = new SourceProvider.Found[2];
        runAll(List.of(() -> found[0] = SourceProvider.find(a), () -> found[1] = SourceProvider.find(b)));

        assertTrue(found[0].text().text.contains("public class Alpha"), found[0].text().text);
        assertTrue(found[1].text().text.contains("public class Beta"), found[1].text().text);
    }

    @Test
    void aClassNamedLikeAPathIsCachedInsideTheCache() throws Exception {
        Path outside = Files.createDirectories(dir.resolve("outside")).toAbsolutePath();
        ClassRef ordinary = classWithoutSources("Plain");
        byte[] bytes = ordinary.container().readClass("org/d/Plain");
        Path jar = dir.resolve("named.jar");
        String name = outside + "\\Evil";
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(name + ".class"));
            out.write(bytes);
            out.closeEntry();
        }
        DecompilerAccess.use((j, top) -> "class Evil {}");
        ClassRef evil = new ClassRef(name, JarContainer.of(jar, "x:named:1", null));
        assertEquals(SourceProvider.Status.TEXT, SourceProvider.find(evil).status());
        awaitIdle();
        try (Stream<Path> files = Files.list(outside)) {
            assertEquals(List.of(), files.toList());
        }
        Path cache = Dirs.cacheDir().resolve("decompiled").resolve(Hashing.of(evil.container().cacheId(), Decompiler.NAME));
        try (Stream<Path> files = Files.list(cache)) {
            assertEquals(1, files.count(), "the code is cached");
        }
    }

    /** Each CLI command and each agent is a process of its own: they share the decompiled code through the disk. */
    @Test
    void anotherProcessReadsTheDecompiledCodeFromTheDisk() throws Exception {
        ClassRef ref = classWithoutSources("Stored");
        assertEquals(SourceProvider.Status.TEXT, SourceProvider.find(ref).status());
        synchronized (SourceProvider.CACHE) {
            SourceProvider.CACHE.clear();
        }
        DecompilerAccess.use((container, top) -> {
            throw new IllegalStateException("decompiled again");
        });
        SourceProvider.Found again = SourceProvider.find(ref);
        assertEquals(SourceProvider.Status.TEXT, again.status());
        assertTrue(again.text().text.contains("class Stored"), again.text().text);
        assertEquals(SourceText.Origin.DECOMPILED, again.text().origin);
    }
}
