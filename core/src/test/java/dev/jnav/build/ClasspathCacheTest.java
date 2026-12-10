package dev.jnav.build;

import dev.jnav.TestBuilds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ClasspathCacheTest {
    @TempDir
    Path dir;

    /** A Gradle build root with one (empty) jar file on its list; the cache only checks that the jar exists. */
    private BuildRoot root() throws IOException {
        Files.writeString(dir.resolve("settings.gradle"), "");
        return new BuildRoot(dir, BuildRoot.Kind.GRADLE);
    }

    private ResolvedBuild result(String key, long timestamp, List<String> failures) throws IOException {
        Path jar = Files.write(dir.resolve("x-1.jar"), new byte[0]);
        List<Artifact> artifacts = List.of(TestBuilds.mainDep("org.x:x:1", jar));
        return new ResolvedBuild(dir.toString(), key, timestamp, artifacts, failures, null, List.of("a note"), 17, null);
    }

    @Test
    void storedListIsLoadedByItsKey() throws IOException {
        BuildRoot root = root();
        String key = BuildInputs.key(root);
        ResolvedBuild stored = result(key, System.currentTimeMillis(), List.of());
        ClasspathCache.store(root, stored);
        assertEquals(stored, ClasspathCache.load(key));
    }

    @Test
    void afterTheBuildFilesChangedOnlyTheLastListIsFound() throws IOException {
        BuildRoot root = root();
        ResolvedBuild stored = result(BuildInputs.key(root), System.currentTimeMillis(), List.of());
        ClasspathCache.store(root, stored);
        Files.writeString(dir.resolve("settings.gradle"), "rootProject.name = 'changed'\n");

        assertNull(ClasspathCache.load(BuildInputs.key(root)));
        assertEquals(stored, ClasspathCache.loadLast(root));
    }

    @Test
    void corruptedEntryIsIgnored() throws IOException {
        String key = "corrupted-" + UUID.randomUUID();
        Path entry = Files.createDirectories(ClasspathCache.dir()).resolve(key + ".json");
        Files.writeString(entry, "{\"artifacts\": [ not json");
        try {
            assertNull(ClasspathCache.load(key));
        } finally {
            Files.delete(entry);
        }
    }

    @Test
    void oldPartialListIsResolvedAgainButStaysTheLastList() throws IOException {
        BuildRoot root = root();
        String key = BuildInputs.key(root);
        long old = System.currentTimeMillis() - ClasspathCache.PARTIAL_TTL_MS - 60_000;
        ClasspathCache.store(root, result(key, old, List.of("project :, configuration compileClasspath: repository down")));

        assertNull(ClasspathCache.load(key));
        assertNotNull(ClasspathCache.loadLast(root));
    }

    @Test
    void oldCompleteListIsStillUsed() throws IOException {
        BuildRoot root = root();
        String key = BuildInputs.key(root);
        long old = System.currentTimeMillis() - ClasspathCache.PARTIAL_TTL_MS - 60_000;
        ClasspathCache.store(root, result(key, old, List.of()));
        assertNotNull(ClasspathCache.load(key));
    }

    @Test
    void threadsOfOneProcessTakeTheLockInTurn() throws Exception {
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxInside = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread t = new Thread(() -> {
                try {
                    ClasspathCache.withLock("test-lock-" + ProcessHandle.current().pid(), () -> {
                        maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                        Thread.sleep(50);
                        inside.decrementAndGet();
                        return null;
                    });
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e); // OverlappingFileLockException before the fix
                    }
                }
            });
            ts.add(t);
            t.start();
        }
        for (Thread t : ts) t.join();
        assertEquals(List.of(), errors);
        assertEquals(1, maxInside.get());
    }
}
