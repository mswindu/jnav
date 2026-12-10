package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ZipsAccess;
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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceOpTest {
    /** A class longer than the 400 lines one call may show. */
    private static final String BIG = big();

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
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private static String big() {
        StringBuilder sb = new StringBuilder("package org.lib;\n\npublic class Big {\n");
        for (int i = 0; i < 500; i++) sb.append("    public int m").append(i).append("() { return ").append(i).append("; }\n");
        return sb.append("}\n").toString();
    }

    private static String source(String name, Integer from, Integer to) {
        return SourceOp.run(ix, ws, name, from, to, null, Style.CLI);
    }

    @Test
    void sourceNamesOnlyBuildsOfThisWorkspace() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        TestBuilds.build(dir.resolve("foreign"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        new Workspace(dir.resolve("foreign"), false).index(Duration.ofSeconds(10));
        Path own = dir.resolve("own");
        TestBuilds.build(own, TestBuilds.testDep(TestBuilds.TOOL, x));

        Workspace w = new Workspace(own, false);
        String out = SourceOp.run(w.index(Duration.ofSeconds(10)), w, "org.x.Tool", null, null, null, Style.CLI);
        assertTrue(out.startsWith("org/x/Tool.java — source (sources.jar), from org.x:x:1 (build: own) "
                + "[test classpath only: NOT available to main code]\n"), out);
    }

    @Test
    void classWithSourcesShowsTheFirstLinesAndHowToReadMore() {
        String out = source("org.lib.Big", null, null);
        assertTrue(out.startsWith("org/lib/Big.java — source (sources.jar), from org.lib:lib:1.0"), out);
        assertTrue(out.contains("Lines 1-300 of " + Text.lines(BIG).length), out);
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
        int total = Text.lines(BIG).length;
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

        String out = SourceOp.run(ix, ws, "META-INF/shared.properties", null, null, "org.bin", Style.CLI);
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
}
