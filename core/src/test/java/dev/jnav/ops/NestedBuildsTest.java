package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.index.ZipsAccess;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Included builds, samples and tools inside a project have dependencies of their own, which are not in the list of the build
 * around them. An answer that something does not exist must name them: else the agent adds a library that is there already.
 */
class NestedBuildsTest {
    private static final String MISSING = "org.gone.Client";

    @TempDir
    Path dir;

    @AfterEach
    void closeJars() throws InterruptedException {
        ZipsAccess.closeAll();
    }

    private void file(String path, String content) throws IOException {
        Path f = dir.resolve(path);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    private static String lookup(Workspace ws, String query) {
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.MCP);
    }

    private static List<String> notSearched(String answer) {
        return answer.lines().filter(l -> l.startsWith("Not searched: ")).toList();
    }

    private Workspace composite() throws IOException {
        file("settings.gradle", "include 'core'\nincludeBuild 'logic'");
        for (String part : List.of("core", "logic", "logic/plugin", "buildSrc")) file(part + "/build.gradle", "");
        file("logic/settings.gradle", "include 'plugin'");
        TestBuilds.buildOf(dir, List.of("", "core"), List.of());
        return new Workspace(dir, false);
    }

    @Test
    void aMissingClassMayBeInABuildInsideTheProject() throws IOException {
        String answer = lookup(composite(), MISSING);
        assertEquals(List.of("Not searched: buildSrc; logic, builds of their own with other dependencies. If your code is in one of them, "
                + "pass project_dir with its directory, for example " + dir.resolve("buildSrc")), notSearched(answer));
        assertTrue(answer.indexOf("Not searched") < answer.indexOf("Otherwise: no class at all in package org.gone"), answer);
        assertTrue(answer.contains("there is no such class on the classpath of what was searched"), answer);
    }

    @Test
    void allNegativeAnswersNameTheBuilds() throws IOException {
        Workspace ws = composite();
        String error = "App.java:1: error: package org.gone does not exist\nimport org.gone.Client;\n"
                + "App.java:9: error: cannot find symbol\n  symbol:   class Client\n  location: class com.app.App\n";
        for (String answer : List.of(lookup(ws, "org.gone:client"),
                SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, MISSING, null, null, null, null, Style.MCP),
                ExplainError.run(ws.index(Duration.ofSeconds(10)), ws, error, Style.MCP))) {
            assertEquals(1, notSearched(answer).size(), answer);
        }
    }

    @Test
    void aProjectWithoutOtherBuildsIsSearchedCompletely() throws IOException {
        file("settings.gradle", "file('.').eachDir { include it.name }");
        file("core/build.gradle", "");
        TestBuilds.buildOf(dir, List.of("", "core"), List.of());
        String answer = lookup(new Workspace(dir, false), MISSING);
        assertEquals(List.of(), notSearched(answer));
        assertTrue(answer.contains("Add the dependency to the build file"), answer);
        assertTrue(answer.contains("there is no such class on the project's classpath"), answer);
    }

    /** Gradle has no project for the folder, nor could it be started there. */
    @Test
    void aGradleFolderThatIsInNoBuildIsNotNamed() throws IOException {
        file("settings.gradle", "// include 'old'");
        file("old/build.gradle", "");
        TestBuilds.buildOf(dir, List.of(""), List.of());
        assertEquals(List.of(), notSearched(lookup(new Workspace(dir, false), MISSING)));
    }

    @Test
    void anIncludedBuildBesideTheProjectIsNamedToo() throws IOException {
        file("side/settings.gradle", "");
        TestBuilds.buildOf(dir.resolve("app"), List.of(""), List.of("../side"));
        String answer = lookup(new Workspace(dir.resolve("app"), false), MISSING);
        assertTrue(notSearched(answer).get(0).endsWith("pass project_dir with its directory: " + dir.resolve("side")), answer);
    }

    /** Gradle knows them, wherever they lie: jnav looks for no builds in hidden folders and in sources. */
    @Test
    void anIncludedBuildInsideTheProjectIsNamedAsGradleReportsIt() throws IOException {
        file("settings.gradle", "includeBuild '.hidden/logic'\nincludeBuild 'bare'\nincludeBuild '.'");
        file(".hidden/logic/settings.gradle", "");
        file("bare/build.gradle", "");
        TestBuilds.buildOf(dir, List.of(""), List.of(".hidden/logic", "bare", ""));
        assertEquals(List.of("Not searched: .hidden/logic, a build of its own with other dependencies. If your code is there, "
                        + "pass project_dir with its directory: " + dir.resolve(".hidden/logic"),
                "Not searched: bare, an included build without a settings file: Gradle cannot open it alone. Its build file names its dependencies."),
                notSearched(lookup(new Workspace(dir, false), MISSING)));
        // the build above answers for it
        String fromBare = notSearched(lookup(new Workspace(dir.resolve("bare"), false), MISSING)).get(1);
        assertTrue(fromBare.contains("/bare, an included build without"), fromBare);
    }

    /** A sample that includes the project around it: the answer for the project does not know the builds of the sample. */
    @Test
    void aBuildAroundTheProjectHidesNoBuildInside() throws IOException {
        file("sample/settings.gradle", "includeBuild('..')");
        file("sample/buildSrc/build.gradle", "");
        file("settings.gradle", "");
        TestBuilds.buildOf(dir.resolve("sample"), List.of(""), List.of(".."));
        String line = notSearched(lookup(new Workspace(dir.resolve("sample"), false), MISSING)).get(0);
        assertTrue(line.startsWith("Not searched: ") && line.contains("; buildSrc, builds of their own"), line);
    }

    /** The project is opened through a link: ".." of the link is another folder. */
    @Test
    void anIncludedBuildBesideTheTargetOfALinkIsNamedWhereItLies() throws IOException {
        file("real/app/settings.gradle", "");
        file("real/logic/settings.gradle", "");
        Path link = Files.createDirectories(dir.resolve("links")).resolve("app");
        try {
            Files.createSymbolicLink(link, dir.resolve("real/app"));
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "no links here: " + e);
        }
        TestBuilds.buildOf(link, List.of(""), List.of("../logic"));
        String line = notSearched(lookup(new Workspace(link, false), MISSING)).get(0);
        assertTrue(line.endsWith(": " + dir.toRealPath().resolve("real/logic")), line);
    }

    /** Another branch of the same project. */
    @Test
    void aWorktreeInsideTheProjectIsNoOtherBuild() throws IOException {
        file("pom.xml", "<project/>");
        file("trees/one/.git", "gitdir: /x/.git/worktrees/one");
        file("trees/one/pom.xml", "<project/>");
        file("trees/one/sample/pom.xml", "<project/>");
        TestBuilds.buildOf(dir, List.of(""), List.of());
        assertEquals(List.of(), notSearched(lookup(new Workspace(dir, false), MISSING)));
    }

    /** A module of a Maven profile that is off, and one that only Maven has in a project that jnav reads with Gradle. */
    @Test
    void modulesThatTheRunLeftOutAreNamed() throws IOException {
        file("settings.gradle", "");
        file("pom.xml", "<project><modules><module>mixed</module></modules></project>");
        file("mixed/pom.xml", "<project/>");
        TestBuilds.buildOf(dir, List.of(""), List.of());
        String answer = lookup(new Workspace(dir, false), MISSING);
        assertTrue(notSearched(answer).get(0).startsWith("Not searched: mixed, a build of its own"), answer);
    }

    /** The answer for the outer one names the inner one. */
    @Test
    void aBuildInsideAnotherThatIsNotSearchedIsLeftOut() throws IOException {
        for (String sample : List.of("sample", "sample/inner", "sample-2")) file(sample + "/pom.xml", "<project/>");
        TestBuilds.buildOf(dir, List.of(""), List.of());
        String answer = lookup(new Workspace(dir, false), MISSING);
        assertTrue(notSearched(answer).get(0).startsWith("Not searched: sample; sample-2, builds"), answer);
    }

    /** The answer says that it may be incomplete anyway. */
    @Test
    void withoutAListOfProjectsNothingIsNamed() throws IOException {
        file("sample/pom.xml", "<project/>");
        TestBuilds.build(dir);
        assertEquals(List.of(), notSearched(lookup(new Workspace(dir, false), MISSING)));
    }

    @Test
    void anIncludedBuildThatIsInTheWorkspaceTooIsSearched() throws IOException {
        TestBuilds.buildOf(dir.resolve("app"), List.of(""), List.of("../side"));
        TestBuilds.buildOf(dir.resolve("side"), List.of(""), List.of());
        assertEquals(List.of(), notSearched(lookup(new Workspace(dir, false), MISSING)));
    }

    @Test
    void ofManyBuildsAFewAreNamed() throws IOException {
        for (int i = 1; i <= 7; i++) file("samples/s" + i + "/pom.xml", "<project/>");
        TestBuilds.buildOf(dir, List.of(""), List.of());
        String line = notSearched(lookup(new Workspace(dir, false), MISSING)).get(0);
        assertTrue(line.startsWith("Not searched: samples/s1; samples/s2; samples/s3; samples/s4; samples/s5; ... and 2 more, builds"), line);
    }

    // ---- a dependency with classes that the project has too ----

    private Workspace withReleasedTool(String source) throws IOException {
        file(source, "");
        Path jar = TestBuilds.toolJar(dir.resolve("repo"));
        TestBuilds.build(dir.resolve("app"), new Artifact(TestBuilds.TOOL, jar.toString(),
                jar.resolveSibling("x-1-sources.jar").toString(), Artifact.MAIN_COMPILE, "compileClasspath"));
        return new Workspace(dir.resolve("app"), false);
    }

    @Test
    void anOldReleaseOfAnOwnClassIsNotTakenForTheProjectsCode() throws IOException {
        Workspace ws = withReleasedTool("app/tool/src/main/java/org/x/Tool.java");
        String note = "NOTE: the project itself has the source of this class: tool/src/main/java/org/x/Tool.java.";
        for (String answer : List.of(lookup(ws, "org.x.Tool"), lookup(ws, "x.Tool"), lookup(ws, "org.x.Tool.run"),
                SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, "org.x.Tool", null, null, null, null, Style.MCP),
                SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, "org.x.Tool", null, null, "run", null, Style.MCP))) {
            assertTrue(answer.startsWith(note), answer);
        }
    }

    /** A stub in the tests, or another class that only has the same simple name, says nothing about the library. */
    @Test
    void aStubOrANamesakeIsNotTheClass() throws IOException {
        file("app/src/main/java/com/app/Tool.java", "");
        Workspace ws = withReleasedTool("app/src/test/java/org/x/Tool.java");
        String answer = lookup(ws, "org.x.Tool");
        assertFalse(answer.contains("NOTE: the project itself"), answer);
        assertTrue(lookup(ws, "Tool").contains("The project itself also has a class with this name"), answer);
    }
}
