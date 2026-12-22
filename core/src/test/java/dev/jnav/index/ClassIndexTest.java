package dev.jnav.index;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which builds of a workspace use a jar, and how {@link ClassIndex#where} names them. */
class ClassIndexTest {
    private static final String TEST_ONLY = "test classpath only: NOT available to main code";
    private static final String RUNTIME_ONLY = "runtime only: NOT on the compile classpath of main code";

    @TempDir
    Path dir;

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private Container jar() throws IOException {
        Path jar = TestBuilds.jar(dir, "x-1", Map.of("org/x/Tool.java", "package org.x; public class Tool {}"));
        return JarContainer.of(jar, "org.x:x:1", null);
    }

    private static Container.Use use(String build, int rank, String scope) {
        return new Container.Use("/work/" + build, build, rank, scope, null);
    }

    private static Container.Use main(String build) {
        return use(build, Artifact.MAIN_COMPILE, "compileClasspath");
    }

    private static Container.Use test(String build) {
        return use(build, Artifact.TEST_COMPILE, "testCompileClasspath");
    }

    private static String where(Container c, Container.Use... uses) {
        return ClassIndex.build(List.of(c), Map.of(c, List.of(uses))).where(c);
    }

    @Test
    void containerWithoutBuildsIsNamedByItsLabel() throws IOException {
        Container c = jar();
        assertEquals("org.x:x:1", where(c));
        JdkContainer jdk = JdkContainer.get();
        assertEquals(jdk.label(), ClassIndex.build(List.of(jdk), Map.of()).where(jdk));
    }

    @Test
    void oneBuild() throws IOException {
        Container c = jar();
        assertEquals("org.x:x:1 (build: a)", where(c, main("a")));
        assertEquals("org.x:x:1 (build: a) [" + TEST_ONLY + "]", where(c, test("a")));
    }

    @Test
    void sameNoteInAllBuildsIsShownOnce() throws IOException {
        Container c = jar();
        assertEquals("org.x:x:1 (build: a, b) [" + TEST_ONLY + "]", where(c, test("a"), test("b")));
        assertEquals("org.x:x:1 (build: a, b)", where(c, main("a"), main("b")));
    }

    @Test
    void notesAreComparedByTextNotByRank() throws IOException {
        Container c = jar();
        assertEquals("org.x:x:1 (build: a, b) [" + TEST_ONLY + "]",
                where(c, test("a"), use("b", Artifact.TEST_RUNTIME, "testRuntimeClasspath")));
    }

    @Test
    void differentNotesNameTheirBuilds() throws IOException {
        Container c = jar();
        assertEquals("org.x:x:1 (build: a, b) [in a: " + TEST_ONLY + "]", where(c, test("a"), main("b")));
        // given out of order: builds are listed by name
        assertEquals("org.x:x:1 (build: a, b, c) [in a: " + RUNTIME_ONLY + "; in b: " + TEST_ONLY + "]",
                where(c, main("c"), use("a", Artifact.MAIN_RUNTIME, "runtimeClasspath"), test("b")));
    }

    @Test
    void otherConfigurationsKeepTheirNames() throws IOException {
        Container c = jar();
        assertEquals("org.x:x:1 (build: a, b, c, d) ["
                        + "in a: only in kapt (not a compile classpath): NOT available to main code; "
                        + "in b: only in integrationTestRuntimeClasspath: NOT available to main code; "
                        + "in d: only in ? (not a compile classpath): NOT available to main code]",
                where(c, use("a", Artifact.OTHER, "kapt"),
                        use("b", Artifact.OTHER_RUNTIME, "integrationTestRuntimeClasspath"),
                        main("c"),
                        use("d", Artifact.OTHER, "?")));
    }

    @Test
    void jarTwiceInOneBuildCountsWithItsBestScope() throws IOException {
        Container c = jar();
        assertEquals("org.x:x:1 (build: a)", where(c, test("a"), main("a")));
        assertEquals(1, ClassIndex.build(List.of(c), Map.of(c, List.of(test("a"), main("a")))).uses(c).size());
    }

    @Test
    void sixBuildsAreNamedInFull() throws IOException {
        Container c = jar();
        assertEquals("org.x:x:1 (build: a, b, c, d, e, f) [" + TEST_ONLY + "]",
                where(c, test("a"), test("b"), test("c"), test("d"), test("e"), test("f")));
    }

    @Test
    void manyBuildsAreCut() throws IOException {
        Container c = jar();
        List<Container.Use> uses = new ArrayList<>();
        for (int i = 1; i <= 14; i++) {
            String b = String.format("b%02d", i);
            uses.add(i % 2 == 1 ? test(b) : main(b));
        }
        assertEquals("org.x:x:1 (build: b01, b02, b03, b04, b05, b06 +8 more) "
                        + "[in b01, b03, b05, b07, b09, b11 +1 more: " + TEST_ONLY + "]",
                where(c, uses.toArray(Container.Use[]::new)));
    }

    @Test
    void indexIsNotCurrentAfterAnotherIndexReReadTheJar() throws IOException {
        Path jar = TestBuilds.jarWithSources(dir.resolve("repo"), "y-1", Map.of("org/y/A.java", "package org.y; public class A {}"));
        JarContainer c = JarContainer.of(jar, "org.y:y:1", null);
        JdkContainer jdk = JdkContainer.get();
        ClassIndex old = ClassIndex.build(List.of(jdk, c), Map.of());
        assertTrue(old.isCurrent(c));

        TestBuilds.replaceJar(jar, Map.of("org/y/A.java", "package org.y; public class A {}",
                "org/y/B.java", "package org.y; public class B {}"));
        // another workspace notices the change and re-reads the jar: refreshIfChanged() is true only for it
        assertTrue(c.refreshIfChanged());
        ClassIndex fresh = ClassIndex.build(List.of(jdk, c), Map.of());

        assertFalse(old.isCurrent(c));
        assertTrue(fresh.isCurrent(c));
        assertTrue(fresh.has("org.y.B"));
        assertTrue(old.isCurrent(jdk));
    }

    @Test
    void eachIndexSeesOnlyItsOwnBuilds() throws IOException {
        Container c = jar();
        ClassIndex one = ClassIndex.build(List.of(c), Map.of(c, List.of(test("one"))));
        ClassIndex two = ClassIndex.build(List.of(c), Map.of(c, List.of(main("two"))));
        assertEquals("org.x:x:1 (build: one) [" + TEST_ONLY + "]", one.where(c));
        assertEquals("org.x:x:1 (build: two)", two.where(c));
    }
}
