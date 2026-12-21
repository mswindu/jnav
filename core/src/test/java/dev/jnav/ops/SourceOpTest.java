package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.JarContainer;
import dev.jnav.index.ZipsAccess;
import dev.jnav.source.DecompilerAccess;
import dev.jnav.source.SourceProvider;
import dev.jnav.util.Deadline;
import dev.jnav.util.Text;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceOpTest {
    /** A class longer than the 400 lines one call may show. */
    private static final String BIG = big();
    /** With a line that looks like the declaration of the package. */
    private static final String LICENSE = "/*\n * Licensed under some license.\npackage deal: none;\n */\n\n// generated\n";

    @TempDir
    static Path base;
    private static Workspace ws;
    private static ClassIndex ix;

    @BeforeAll
    static void buildProject() throws IOException {
        Path repo = Files.createDirectories(base.resolve("repo"));
        Path lib = TestBuilds.jarWithSources(repo, "lib-1.0", Map.of(
                "org/lib/Greeter.java", TestBuilds.GREETER,
                "org/lib/Big.java", BIG,
                "org/lib/Licensed.java", LICENSE + "package org.lib;\n\npublic class Licensed {\n    public int one() { return 1; }\n}\n",
                "org/lib/Noted.java", "/* one line */\npackage org.lib;\n\npublic class Noted {}\n",
                "META-INF/lib.properties", "greeting=hi\n",
                "META-INF/shared.properties", "from=lib\n"));
        // no bin-2.0-sources.jar anywhere: its classes are decompiled
        Path bin = TestBuilds.jar(repo, "bin-2.0", Map.of(
                "org/bin/Hidden.java", "package org.bin; public class Hidden { public int answer() { return 42; } }",
                "META-INF/shared.properties", "from=bin\n"));
        Path project = base.resolve("project");
        TestBuilds.build(project,
                TestBuilds.mainDep("org.lib:lib:1.0", lib),
                TestBuilds.mainDep("org.bin:bin:2.0", bin));
        ws = new Workspace(project, false);
        ix = ws.index(Duration.ofSeconds(10));
    }

    @TempDir
    Path dir;

    @AfterEach
    void closeJars() throws InterruptedException {
        DecompilerAccess.reset();
        ZipsAccess.closeAll();
    }

    private static String big() {
        StringBuilder sb = new StringBuilder("package org.lib;\n\npublic class Big {\n");
        for (int i = 0; i < 500; i++) sb.append("    public int m").append(i).append("() { return ").append(i).append("; }\n");
        return sb.append("}\n").toString();
    }

    private static String source(String name, Integer from, Integer to) {
        return SourceOp.run(ix, ws, name, from, to, null, null, Style.CLI);
    }

    private static final String SLOW = "package org.s; public class Slow { public int run() { return 1; } }";

    private static <T> T within(Duration budget, Supplier<T> call) {
        return Deadline.call(System.nanoTime() + budget.toNanos(), call);
    }

    /** A project whose only jar has no sources: its code comes from the decompiler. */
    private Workspace projectWithoutSources() throws IOException {
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), "slow-1", Map.of("org/s/Slow.java", SLOW));
        TestBuilds.build(dir.resolve("own"), TestBuilds.mainDep("org.s:slow:1", jar));
        Workspace w = new Workspace(dir.resolve("own"), false);
        w.index(Duration.ofSeconds(10));
        return w;
    }

    private static String source(Workspace w, Duration budget) {
        return within(budget, () -> SourceOp.run(w.index(Duration.ZERO), w, "org.s.Slow", null, null, null, null, Style.CLI));
    }

    @Test
    void codeStillBeingDecompiledAsksToRepeatTheCall() throws Exception {
        Workspace w = projectWithoutSources();
        CountDownLatch release = new CountDownLatch(1);
        DecompilerAccess.use((jar, top) -> {
            release.await(20, TimeUnit.SECONDS);
            return SLOW.replace("; public", ";\n\npublic");
        });
        try {
            String out = source(w, Duration.ofMillis(300));
            assertTrue(out.contains("No sources jar for org.s.Slow (org.s:slow:1 (build: own)); its code is being decompiled "
                    + "right now (large classes take up to a minute). Repeat this same call in a minute."), out);
            for (String wrong : new String[] {"decompilation failed", "Nothing named", "not on the classpath"}) {
                assertFalse(out.contains(wrong), out);
            }
            String method = within(Duration.ofMillis(300),
                    () -> Lookup.run(w.index(Duration.ZERO), w, "org.s.Slow.run", false, Style.CLI));
            assertTrue(method.contains("public int run()"), method);
            assertTrue(method.contains("(no sources; the code is still being decompiled: repeat this call in a minute"), method);

            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String again = source(w, Duration.ZERO);
            while (!again.contains("return 1;") && System.nanoTime() < deadline) {
                Thread.sleep(20);
                again = source(w, Duration.ZERO);
            }
            assertTrue(again.contains("return 1;"), again);
        } finally {
            release.countDown();
        }
    }

    @Test
    void aBusyDecompilerAsksToRepeatTheCall() throws Exception {
        Workspace w = projectWithoutSources();
        CountDownLatch release = new CountDownLatch(1);
        DecompilerAccess.use((jar, top) -> {
            release.await(20, TimeUnit.SECONDS);
            return "class X {}";
        });
        try {
            for (String n : new String[] {"Busy1", "Busy2"}) {
                Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo-" + n)), n, Map.of(
                        "org/b/" + n + ".java", "package org.b; public class " + n + " {}"));
                within(Duration.ZERO, () -> SourceProvider.find(new ClassRef("org.b." + n, JarContainer.of(jar, "org.b:" + n + ":1", null))));
            }
            assertEquals(0, DecompilerAccess.freePermits());
            String out = source(w, Duration.ofMillis(300));
            assertTrue(out.contains("; the decompiler is busy with other classes right now. Repeat this same call in a minute."), out);
            String method = within(Duration.ofMillis(300),
                    () -> Lookup.run(w.index(Duration.ZERO), w, "org.s.Slow.run", false, Style.CLI));
            assertTrue(method.contains("public int run()"), method);
            assertTrue(method.contains("(no sources; the decompiler is busy with other classes: repeat this call in a minute"), method);
        } finally {
            release.countDown();
        }
    }

    @Test
    void sourceNamesOnlyBuildsOfThisWorkspace() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        TestBuilds.build(dir.resolve("foreign"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        new Workspace(dir.resolve("foreign"), false).index(Duration.ofSeconds(10));
        Path own = dir.resolve("own");
        TestBuilds.build(own, TestBuilds.testDep(TestBuilds.TOOL, x));

        Workspace w = new Workspace(own, false);
        String out = SourceOp.run(w.index(Duration.ofSeconds(10)), w, "org.x.Tool", null, null, null, null, Style.CLI);
        assertTrue(out.startsWith("org/x/Tool.java — source (sources.jar), from org.x:x:1 (build: own) "
                + "[test classpath only: NOT available to main code]\n"), out);
    }

    @Test
    void classWithSourcesShowsTheFirstLinesAndHowToReadMore() {
        String out = source("org.lib.Big", null, null);
        assertTrue(out.startsWith("org/lib/Big.java — source (sources.jar), from org.lib:lib:1.0"), out);
        assertTrue(out.contains("Lines 1-300 of " + BIG.lines().count()), out);
        assertTrue(out.contains("More: jnav source \"org.lib.Big\" 301 "), out);
    }

    @Test
    void explicitRangeIsShown() {
        String out = source("org.lib.Big", 10, 20);
        // line 4 is m0: lines 10-20 are m6..m16
        assertTrue(out.contains("Lines 10-20 of "), out);
        assertTrue(out.contains("public int m6()"), out);
        assertTrue(out.contains("public int m16()"), out);
        assertFalse(out.contains("public int m5()"), out);
        assertFalse(out.contains("public int m17()"), out);
    }

    @Test
    void rangeEndingAfterTheFileStopsAtItsLastLine() {
        long total = BIG.lines().count();
        String out = source("org.lib.Big", 500, 9999);
        assertTrue(out.contains("Lines 500-" + total + " of " + total), out);
        assertFalse(out.contains("More:"), out);
    }

    @Test
    void rangeWiderThanTheLimitIsCut() {
        String out = source("org.lib.Big", 1, 1000);
        assertTrue(out.contains("Lines 1-400 of "), out);
        assertTrue(out.contains("More: jnav source \"org.lib.Big\" 401 "), out);
    }

    @Test
    void classWithoutSourcesIsDecompiled() {
        String out = source("org.bin.Hidden", null, null);
        assertTrue(out.contains("decompiled (") && out.contains("no sources available"), out);
        assertTrue(out.contains("class Hidden"), out);
        assertTrue(out.contains("return 42;"), out);
    }

    @Test
    void nestedClassShowsOnlyItsOwnLines() {
        for (String name : new String[] {"Greeter.Inner", "org.lib.Greeter$Inner"}) {
            String out = source(name, null, null);
            assertTrue(out.contains("public static class Inner"), name + ": " + out);
            assertFalse(out.contains("repeat(times)"), name + ": " + out);
        }
    }

    @Test
    void nestedClassInBinaryFormWithoutPackageIsFound() {
        String out = source("Greeter$Inner", null, null);
        assertTrue(out.contains("public static class Inner"), out);
        assertFalse(out.contains("there is no such class"), out);
    }

    @Test
    void fileNameAsJnavPrintsItIsAClass() {
        String out = source("org/lib/Greeter.java", null, null);
        assertTrue(out.startsWith("org/lib/Greeter.java — source (sources.jar)"), out);
        assertTrue(out.contains("public class Greeter"), out);
    }

    @Test
    void resourceFileShowsItsContent() {
        String out = source("META-INF/lib.properties", null, null);
        assertTrue(out.startsWith("1 file matches 'META-INF/lib.properties'."), out);
        assertTrue(out.contains("greeting=hi"), out);
    }

    @Test
    void missingResourceIsReported() {
        String out = source("META-INF/nope.properties", null, null);
        assertTrue(out.startsWith("No resource matching 'META-INF/nope.properties' in the dependency jars"), out);
    }

    @Test
    void artifactPicksOneOfTwoJarsWithTheSameResource() {
        String both = source("META-INF/shared.properties", null, null);
        assertTrue(both.startsWith("2 files match"), both);

        String out = SourceOp.run(ix, ws, "META-INF/shared.properties", null, null, null, "org.bin", Style.CLI);
        assertTrue(out.startsWith("1 file matches"), out);
        assertTrue(out.contains("from=bin"), out);
        assertFalse(out.contains("from=lib"), out);
    }

    @Test
    void emptyNameShowsExamples() {
        assertTrue(source(" ", null, null).startsWith("Empty name. Examples: "));
        assertTrue(source(null, null, null).startsWith("Empty name. Examples: "));
    }

    @Test
    void unknownClassIsNotFound() {
        String out = source("org.lib.Nope", null, null);
        assertTrue(out.startsWith("Nothing named 'org.lib.Nope' was found"), out);
    }

    @Test
    void namesOfOnlyDotsOrDollarsAreNotFound() {
        for (String name : new String[] {"$", "$$", ".", ".."}) {
            String out = source(name, null, null);
            assertTrue(out.startsWith("Nothing named '" + name + "' was found"), name + ": " + out);
        }
    }

    // ---- the comment before the package ----

    @Test
    void theLicenseIsNotShownUnlessItsLinesAreAskedFor() {
        String out = source("org.lib.Licensed", null, null);
        assertTrue(out.contains("Lines 7-11 of 11 (1-6: a comment, not shown):\n 7| package org.lib;\n"), out);
        assertFalse(out.contains("Licensed under"), out);
        assertTrue(out.contains("11| }"), out);

        String asked = source("org.lib.Licensed", 1, null);
        assertTrue(asked.contains("Lines 1-11 of 11:\n 1| /*\n 2|  * Licensed under some license.\n"), asked);
    }

    @Test
    void theEndOfTheRangeIsKept() {
        assertTrue(source("org.lib.Licensed", null, 9).contains("Lines 7-9 of 11 (1-6: a comment, not shown):"));
        // nothing else would be left
        assertTrue(source("org.lib.Licensed", null, 3).contains("Lines 1-3 of 11:\n1| /*"));
    }

    /** To say that a line is missing costs as much as the line. */
    @Test
    void aShortCommentIsShown() {
        assertTrue(source("org.lib.Noted", null, null).contains("Lines 1-4 of 4:\n1| /* one line */\n"));
    }
}
