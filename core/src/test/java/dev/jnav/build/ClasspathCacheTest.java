package dev.jnav.build;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.jnav.TestBuilds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ClasspathCacheTest {
    @TempDir
    Path dir;

    /** A Gradle build root with one (empty) jar file on its list; the cache only checks that the jar exists. */
    private BuildRoot root() throws IOException {
        TestBuilds.settingsGradle(dir, "");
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
        assertSameList(stored, ClasspathCache.load(key, root));
    }

    /** The folders are relative to the root, so they are right in every copy of the build. */
    @Test
    void aCopyGetsTheFoldersOfTheProjectsToo() throws IOException {
        BuildRoot a = new BuildRoot(Files.createDirectories(dir.resolve("a")), BuildRoot.Kind.GRADLE);
        BuildRoot b = new BuildRoot(Files.createDirectories(dir.resolve("b")), BuildRoot.Kind.GRADLE);
        String key = "folders-" + UUID.randomUUID();
        List<ResolvedBuild.Module> modules = List.of(new ResolvedBuild.Module("", null, true), new ResolvedBuild.Module("core", 17, false));
        ClasspathCache.store(a, new ResolvedBuild(a.dir().toString(), key, System.currentTimeMillis(), List.of(), List.of(), null, List.of(),
                17, null, null, false, modules, List.of("../side")));
        assertEquals(modules, ClasspathCache.load(key, b).modules());
        assertEquals(List.of("../side"), ClasspathCache.load(key, b).includedBuilds());
    }

    @Test
    void afterTheBuildFilesChangedOnlyTheLastListIsFound() throws IOException {
        BuildRoot root = root();
        ResolvedBuild stored = result(BuildInputs.key(root), System.currentTimeMillis(), List.of());
        ClasspathCache.store(root, stored);
        TestBuilds.settingsGradle(dir, "rootProject.name = 'changed'\n");

        assertNull(ClasspathCache.load(BuildInputs.key(root), root));
        assertSameList(stored, ClasspathCache.loadLast(root));
    }

    /** The last list may be from a version of jnav that did not know the modules, or knew only their folders. */
    @Test
    void aListOfAnOlderVersionIsReadWithoutModules() throws IOException {
        BuildRoot root = root();
        ClasspathCache.store(root, result(BuildInputs.key(root), System.currentTimeMillis(), List.of()));
        Path last = lastList(root);
        JsonObject json = JsonParser.parseString(Files.readString(last)).getAsJsonObject();
        for (JsonElement a : json.getAsJsonArray("artifacts")) a.getAsJsonObject().remove("modules");
        json.remove("modules");
        for (String projects : new String[] {null, "[\"\", \"core\"]"}) {
            if (projects != null) json.add("projects", JsonParser.parseString(projects));
            Files.writeString(last, json.toString());
            ResolvedBuild b = ClasspathCache.loadLast(root);
            assertEquals(List.of("org.x:x:1"), b.artifacts().stream().map(Artifact::coords).toList());
            assertNull(b.modules());
            assertNull(b.artifacts().get(0).modules());
            assertEquals(17, b.javaRelease());
        }
    }

    private static Path lastList(BuildRoot root) throws IOException {
        try (Stream<Path> files = Files.list(ClasspathCache.dir())) {
            for (Path f : files.filter(p -> p.getFileName().toString().startsWith("last-")).toList()) {
                String stored = JsonParser.parseString(Files.readString(f)).getAsJsonObject().get("root").getAsString();
                if (stored.equals(root.dir().toString())) return f;
            }
        }
        throw new IOException("no last list of " + root.dir());
    }

    @Test
    void corruptedEntryIsIgnored() throws IOException {
        String key = "corrupted-" + UUID.randomUUID();
        Path entry = Files.createDirectories(ClasspathCache.dir()).resolve(key + ".json");
        Files.writeString(entry, "{\"artifacts\": [ not json");
        try {
            assertNull(ClasspathCache.load(key, new BuildRoot(dir, BuildRoot.Kind.GRADLE)));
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

        assertNull(ClasspathCache.load(key, root));
        assertNotNull(ClasspathCache.loadLast(root));
    }

    @Test
    void oldCompleteListIsStillUsed() throws IOException {
        BuildRoot root = root();
        String key = BuildInputs.key(root);
        long old = System.currentTimeMillis() - ClasspathCache.PARTIAL_TTL_MS - 60_000;
        ClasspathCache.store(root, result(key, old, List.of()));
        assertNotNull(ClasspathCache.load(key, root));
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

    private static void assertSameList(ResolvedBuild expected, ResolvedBuild actual) {
        assertNotNull(actual);
        assertEquals(expected.key(), actual.key());
        assertEquals(expected.root(), actual.root());
        assertEquals(expected.artifacts(), actual.artifacts());
        assertEquals(expected.failures(), actual.failures());
        assertEquals(expected.notes(), actual.notes());
    }

    // ---- one list for every copy of a build -------------------------------------------------------------

    private static String uniqueKey() {
        return "shared-" + UUID.randomUUID();
    }

    private static BuildRoot gradle(Path d) throws IOException {
        Files.createDirectories(d);
        return new BuildRoot(d, BuildRoot.Kind.GRADLE);
    }

    private static Path file(Path f) throws IOException {
        Files.createDirectories(f.getParent());
        return Files.write(f, new byte[0]);
    }

    private static ResolvedBuild list(BuildRoot root, String key, Artifact... artifacts) {
        return new ResolvedBuild(root.dir().toString(), key, System.currentTimeMillis(), List.of(artifacts), List.of(),
                null, List.of(), 17, null);
    }

    private static Artifact dep(Path jar, Path sources) {
        return new Artifact("org.x:x:1", jar.toString(), sources == null ? null : sources.toString(), Artifact.MAIN_COMPILE,
                "compileClasspath");
    }

    @Test
    void aListOfAnotherCopyIsServedForThisCopy() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        Path jar = file(dir.resolve("m2/x-1.jar"));
        String key = uniqueKey();
        ClasspathCache.store(a, list(a, key, dep(jar, null)));

        ResolvedBuild got = ClasspathCache.load(key, b);
        assertNotNull(got);
        assertEquals(b.dir().toString(), got.root());
        assertEquals(List.of(dep(jar, null)), got.artifacts());
    }

    @Test
    void jarsInsideTheOtherCopyAreTakenFromThisCopy() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String rel = ".m2/repo/x-1.jar";
        String relSources = ".m2/repo/x-1-sources.jar";
        String key = uniqueKey();
        ClasspathCache.store(a, list(a, key, dep(file(a.dir().resolve(rel)), file(a.dir().resolve(relSources)))));
        file(b.dir().resolve(rel));
        file(b.dir().resolve(relSources));

        ResolvedBuild got = ClasspathCache.load(key, b);
        assertNotNull(got);
        assertEquals(List.of(dep(b.dir().resolve(rel), b.dir().resolve(relSources))), got.artifacts());
    }

    @Test
    void aJarThisCopyDoesNotHaveMakesItResolveItself() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String key = uniqueKey();
        ClasspathCache.store(a, list(a, key, dep(file(a.dir().resolve("libs/x-1.jar")), null)));
        assertNull(ClasspathCache.load(key, b));
    }

    @Test
    void theCopyThatResolvedMayBeGone() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String key = uniqueKey();
        ClasspathCache.store(a, list(a, key, dep(file(a.dir().resolve("libs/x-1.jar")), null)));
        file(b.dir().resolve("libs/x-1.jar"));
        Files.delete(a.dir().resolve("libs/x-1.jar"));

        ResolvedBuild got = ClasspathCache.load(key, b);
        assertNotNull(got);
        assertEquals(List.of(dep(b.dir().resolve("libs/x-1.jar"), null)), got.artifacts());
    }

    @Test
    void sourcesThisCopyDoesNotHaveAreDropped() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        Path jar = file(dir.resolve("m2/x-1.jar"));
        String key = uniqueKey();
        ClasspathCache.store(a, list(a, key, dep(jar, file(a.dir().resolve("src-jars/x-1-sources.jar")))));

        ResolvedBuild got = ClasspathCache.load(key, b);
        assertNotNull(got);
        assertEquals(List.of(dep(jar, null)), got.artifacts());
    }

    @Test
    void pathsReportedThroughTheRealPathOfTheOtherCopyAreMoved() throws IOException {
        Path real = Files.createDirectories(dir.resolve("real/app"));
        Path link = dir.resolve("link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "cannot create links here: " + e);
        }
        BuildRoot a = new BuildRoot(link, BuildRoot.Kind.GRADLE);
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String key = uniqueKey();
        // Gradle reports real paths, the root is the path as given
        ClasspathCache.store(a, list(a, key, dep(file(real.toRealPath().resolve("libs/x-1.jar")), null)));
        file(b.dir().resolve("libs/x-1.jar"));

        ResolvedBuild got = ClasspathCache.load(key, b);
        assertNotNull(got);
        assertEquals(List.of(dep(b.dir().resolve("libs/x-1.jar"), null)), got.artifacts());
    }

    @Test
    void aPathThatOnlyStartsWithTheSameTextIsNotMoved() throws IOException {
        BuildRoot a = gradle(dir.resolve("app"));
        BuildRoot other = gradle(dir.resolve("other"));
        Path jar = file(dir.resolve("app2/x-1.jar"));
        String key = uniqueKey();
        ClasspathCache.store(a, list(a, key, dep(jar, null)));

        ResolvedBuild got = ClasspathCache.load(key, other);
        assertNotNull(got);
        assertEquals(List.of(dep(jar, null)), got.artifacts());
    }

    @Test
    void messagesNameThisCopy() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/my app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String key = uniqueKey();
        String aDir = a.dir().toString();
        ClasspathCache.store(a, new ResolvedBuild(aDir, key, System.currentTimeMillis(), List.of(),
                List.of("module " + aDir + File.separator + "sub failed"), "cannot read " + aDir + File.separator + "pom.xml",
                List.of("settings: " + aDir + File.separator + "s.xml", "other: " + aDir + "2" + File.separator + "x"),
                null, "run: jnav maven \"" + aDir + "\" --compile"));

        ResolvedBuild got = ClasspathCache.load(key, b);
        assertNotNull(got);
        String bDir = b.dir().toString();
        assertEquals(List.of("module " + bDir + File.separator + "sub failed"), got.failures());
        assertEquals(List.of("settings: " + bDir + File.separator + "s.xml", "other: " + aDir + "2" + File.separator + "x"),
                got.notes());
        assertEquals("run: jnav maven \"" + bDir + "\" --compile", got.hint());
        assertEquals("cannot read " + bDir + File.separator + "pom.xml", got.error());
    }

    @Test
    void anEntryWithoutARootIsServedAsItIs() throws IOException {
        BuildRoot b = gradle(dir.resolve("p2/app"));
        Path jar = file(dir.resolve("m2/x-1.jar"));
        String key = uniqueKey();
        Path entry = Files.createDirectories(ClasspathCache.dir()).resolve(key + ".json");
        Files.writeString(entry, "{\"key\": \"" + key + "\", \"timestamp\": " + System.currentTimeMillis()
                + ", \"artifacts\": [{\"coords\": \"org.x:x:1\", \"jar\": " + new com.google.gson.Gson().toJson(jar.toString())
                + ", \"rank\": 0, \"scope\": \"compileClasspath\"}], \"failures\": [], \"notes\": []}");
        ResolvedBuild got = ClasspathCache.load(key, b);
        assertNotNull(got);
        assertEquals(jar.toString(), got.artifacts().get(0).jar());
    }

    @Test
    void eachCopyGetsItsOwnPathsWhenTheyTakeTurnsResolving() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String rel = "libs/x-1.jar";
        String key = uniqueKey();
        ClasspathCache.store(a, list(a, key, dep(file(a.dir().resolve(rel)), null)));
        ClasspathCache.store(b, list(b, key, dep(file(b.dir().resolve(rel)), null)));

        ResolvedBuild got = ClasspathCache.load(key, a);
        assertNotNull(got);
        assertEquals(List.of(dep(a.dir().resolve(rel), null)), got.artifacts());
    }

    @Test
    void aListThatDependsOnFilesOutsideTheBuildIsNotShared() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        Path jar = file(dir.resolve("m2/x-1.jar"));
        String key = uniqueKey();
        ClasspathCache.store(a, new ResolvedBuild(a.dir().toString(), key, System.currentTimeMillis(), List.of(dep(jar, null)),
                List.of(), null, List.of(), null, null, null, true, null, null));
        assertNull(ClasspathCache.load(key, b));
        assertNotNull(ClasspathCache.load(key, a));

        // the other copy resolves for itself and must not take the place of the first one's list
        ClasspathCache.store(b, new ResolvedBuild(b.dir().toString(), key, System.currentTimeMillis(), List.of(dep(jar, null)),
                List.of(), null, List.of(), null, null, null, true, null, null));
        assertEquals(a.dir().toString(), ClasspathCache.load(key, a).root());
        assertEquals(b.dir().toString(), ClasspathCache.load(key, b).root());
    }

    @Test
    void aBrokenEntryIsAMissNotAnError() throws IOException {
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String key = uniqueKey();
        Path entry = Files.createDirectories(ClasspathCache.dir()).resolve(key + ".json");
        Files.writeString(entry, "{\"root\": \"/elsewhere\", \"key\": \"" + key + "\", \"artifacts\": [null], \"failures\": []}");
        assertNull(ClasspathCache.load(key, b));
    }

    @Test
    void credentialsInAListStoredByAnOlderVersionAreHidden() throws IOException {
        BuildRoot root = root();
        String key = BuildInputs.key(root);
        ClasspathCache.store(root, result(key, System.currentTimeMillis(), List.of("Could not GET 'http://bob:S3cretPw@h/x'")));
        assertEquals(List.of("Could not GET 'http://***@h/x'"), ClasspathCache.load(key, root).failures());
    }

    /** A folder of the copy may be a link to another computer, which must not be contacted before the copy is trusted. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void aJarBehindAFolderLinkedToTheNetworkIsNotTakenFromACopy() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String key = uniqueKey();
        ClasspathCache.store(a, list(a, key, dep(file(a.dir().resolve("repo/x-1.jar")), null)));
        String local = file(dir.resolve("share/x-1.jar")).getParent().toAbsolutePath().toString();
        Path share = Path.of("\\\\localhost\\" + local.charAt(0) + "$" + local.substring(2));
        assumeTrue(Files.isRegularFile(share.resolve("x-1.jar")), "no access to " + share);
        try {
            Files.createSymbolicLink(b.dir().resolve("repo"), share);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "cannot create links here: " + e);
        }
        assertNull(ClasspathCache.load(key, b));
    }

    /** One checkout has built the jar, another has not: the list is the same, so neither makes the other run Gradle. */
    @Test
    void aJarNamedByFileMayBeMissingInACopy() throws IOException {
        BuildRoot a = gradle(dir.resolve("p1/app"));
        BuildRoot b = gradle(dir.resolve("p2/app"));
        String rel = "gen/client.jar";
        String key = uniqueKey();
        Path built = file(a.dir().resolve(rel));
        ClasspathCache.store(a, list(a, key, TestBuilds.localJar(rel, built)));

        ResolvedBuild inB = ClasspathCache.load(key, b);
        assertNotNull(inB);
        Artifact moved = TestBuilds.localJar(rel, b.dir().resolve(rel));
        assertEquals(List.of(moved), inB.artifacts());
        assertEquals(List.of(moved), inB.absentJars(b.dir()));
        assertEquals(List.of(), ClasspathCache.load(key, a).absentJars(a.dir()));

        file(b.dir().resolve(rel));
        assertEquals(List.of(), inB.absentJars(b.dir()));
        Files.delete(built); // gradle clean
        assertNotNull(ClasspathCache.loadLast(a));
        assertEquals(1, ClasspathCache.load(key, a).absentJars(a.dir()).size());
    }
}
