package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ZipsAccess;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Lookups in projects with dependency jars (JDK-only lookups are in {@link ResolverLookupTest}). */
class LookupDepsTest {
    private static final String DEFINITIVE = "there is no such class on the project's classpath";
    private static final String INCOMPLETE = "results may be incomplete";

    /**
     * Jars shared by all tests, and a complete build "project" that uses them. Other builds use copies of the jars:
     * jar containers are shared by the whole process and their list of builds is not per workspace (a known issue),
     * so "From:" would also name builds of other tests.
     */
    @TempDir
    static Path base;
    private static Path lib;
    private static Path project;

    @TempDir
    Path dir;

    @BeforeAll
    static void buildProject() throws IOException {
        Path repo = Files.createDirectories(base.resolve("repo"));
        lib = TestBuilds.jarWithSources(repo, "lib-1.0", Map.of("org/lib/Greeter.java", TestBuilds.GREETER));
        Path testlib = TestBuilds.jar(repo, "testlib-1.0", Map.of(
                "org/testonly/Fixture.java", "package org.testonly; public class Fixture {}"));
        // no bin-2.0-sources.jar anywhere: its code is decompiled
        Path bin = TestBuilds.jar(repo, "bin-2.0", Map.of("org/bin/Hidden.java", """
                package org.bin;

                public class Hidden {
                    public int answer() {
                        return secret() * 6;
                    }

                    private int secret() {
                        return 7;
                    }
                }
                """));
        project = base.resolve("project");
        Path own = Files.createDirectories(project.resolve("src/main/java/com/app"));
        Files.writeString(own.resolve("Own.java"), "package com.app; public class Own {}");
        TestBuilds.build(project,
                TestBuilds.mainDep("org.lib:lib:1.0", lib),
                TestBuilds.testDep("org.testonly:testlib:1.0", testlib),
                TestBuilds.mainDep("org.bin:bin:2.0", bin));
    }

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private static String lookup(Path start, String query) {
        Workspace ws = new Workspace(start, false);
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.CLI);
    }

    @Test
    void classFromAJarListsItsPublicMembersAndTheArtifact() {
        String out = lookup(project, "Greeter");
        assertTrue(out.startsWith("public class Greeter"), out);
        assertTrue(out.contains("From: org.lib:lib:1.0 (build: project)\n"), out);
        assertTrue(out.contains("Code: source available (sources.jar)"), out);
        assertTrue(out.contains("public String hello(String)"), out);
        assertTrue(out.contains("Nested types: class Inner\n"), out);
        assertFalse(out.contains(INCOMPLETE), out);
    }

    @Test
    void methodShowsTheCodeOfEachOverloadFromTheSourcesJar() {
        String out = lookup(project, "Greeter.hello");
        assertTrue(out.startsWith("Method org.lib.Greeter.hello (2 overloads)"), out);
        assertTrue(out.contains("return \"hi \" + name;"), out);
        assertTrue(out.contains("return (\"hi \" + name).repeat(times);"), out);
    }

    @Test
    void parameterTypesChooseTheOverload() {
        String out = lookup(project, "Greeter.hello(String, int)");
        assertTrue(out.contains("return (\"hi \" + name).repeat(times);"), out);
        assertFalse(out.contains("return \"hi \" + name;"), out);
        assertTrue(out.contains("Other overloads:\n  public String hello(String)"), out);
    }

    @Test
    void methodOfAJarWithoutSourcesShowsTheDecompiledCode() {
        String out = lookup(project, "org.bin.Hidden.answer");
        assertTrue(out.startsWith("Method org.bin.Hidden.answer"), out);
        assertTrue(out.contains("Code: decompiled ("), out);
        assertTrue(out.contains("return this.secret() * 6;"), out);
    }

    @Test
    void privateMembersAreListedOnlyWhenAllMembersAreAsked() {
        Workspace ws = new Workspace(project, false);
        String publicOnly = Lookup.run(ws.index(Duration.ofSeconds(10)), ws, "org.bin.Hidden", false, Style.CLI);
        String all = Lookup.run(ws.index(Duration.ofSeconds(10)), ws, "org.bin.Hidden", true, Style.CLI);
        assertFalse(publicOnly.contains("secret()"), publicOnly);
        assertTrue(publicOnly.contains("(public and protected members; private ones with all_members=true)"), publicOnly);
        assertTrue(all.contains("private int secret()"), all);
    }

    @Test
    void nestedClassInBinaryFormWithoutPackageIsFound() {
        String out = lookup(project, "Greeter$Inner");
        assertTrue(out.contains("Full name: org.lib.Greeter.Inner"), out);
        assertTrue(lookup(project, "Greeter$Inner.run").startsWith("Method org.lib.Greeter.Inner.run"));
        assertTrue(lookup(project, "Map$Entry").startsWith("public interface Map.Entry<K, V>"));
    }

    @Test
    void differentVersionsOfTheLibraryInTwoBuildsAskForProjectDir() throws IOException {
        Path repo = Files.createDirectories(dir.resolve("repo"));
        Path lib1 = Files.copy(lib, repo.resolve("lib-1.0.jar"));
        Path lib2 = Files.copy(lib, repo.resolve("lib-2.0.jar"));
        TestBuilds.build(dir.resolve("ws/one"), TestBuilds.mainDep("org.lib:lib:1.0", lib1));
        Path two = dir.resolve("ws/two");
        TestBuilds.build(two, TestBuilds.mainDep("org.lib:lib:2.0", lib2));

        String out = lookup(dir.resolve("ws"), "org.lib.Greeter");
        assertTrue(out.contains("NOTE: the builds of this workspace use different versions of this library. Shown: org.lib:lib:1.0."), out);
        assertTrue(out.contains("Other: org.lib:lib:2.0 (build: two)"), out);
        assertTrue(out.contains("pass project_dir with its directory: " + two), out);
    }

    @Test
    void anotherArtifactWithTheSameClassIsNamed() throws IOException {
        Path repo = Files.createDirectories(dir.resolve("repo"));
        Path lib1 = Files.copy(lib, repo.resolve("lib-1.0.jar"));
        Path fork = Files.copy(lib, repo.resolve("greeter-fork-1.0.jar"));
        Path build = dir.resolve("build");
        TestBuilds.build(build, TestBuilds.mainDep("org.lib:lib:1.0", lib1), TestBuilds.mainDep("org.fork:greeter-fork:1.0", fork));

        String out = lookup(build, "org.lib.Greeter");
        assertTrue(out.contains("From: org.lib:lib:1.0"), out);
        assertTrue(out.contains("Also in: org.fork:greeter-fork:1.0"), out);
        assertFalse(out.contains("different versions"), out);
    }

    @Test
    void jarOnlyInTestScopeIsMarked() {
        String out = lookup(project, "org.testonly.Fixture");
        assertTrue(out.contains("From: org.testonly:testlib:1.0 (build: project) [test classpath only: NOT available to main code]"), out);
    }

    @Test
    void projectClassIsRedirectedToItsSourceFile() {
        String out = lookup(project, "Own");
        assertTrue(out.startsWith("'Own' is a class of this project, not a library"), out);
        assertTrue(out.contains("com.app.Own  ->  src/main/java/com/app/Own.java"), out);
    }

    @Test
    void siblingModuleJarIsProjectCodeNotADependency() throws IOException {
        Path app = Files.createDirectories(dir.resolve("app"));
        Files.writeString(app.resolve("pom.xml"),
                "<project><groupId>t</groupId><artifactId>app</artifactId><version>1</version></project>");
        Path core = Files.createDirectories(app.resolve("core"));
        Files.writeString(core.resolve("pom.xml"),
                "<project><parent><groupId>t</groupId><artifactId>app</artifactId></parent><artifactId>core</artifactId></project>");
        String engine = "package t.core; public class Engine { public void start() {} }";
        Files.writeString(Files.createDirectories(core.resolve("src/main/java/t/core")).resolve("Engine.java"), engine);
        // the module as installed in the local repository, possibly older than its sources
        Path installed = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), "core-1",
                Map.of("t/core/Engine.java", engine));
        TestBuilds.build(app, TestBuilds.mainDep("t:core:1", installed));

        String out = lookup(app, "t.core.Engine");
        assertTrue(out.startsWith("'t.core.Engine' is a class of this project"), out);
        assertTrue(out.contains("core/src/main/java/t/core/Engine.java"), out);
        assertFalse(out.contains("t:core:1"), out);
    }

    @Test
    void unknownClassInACompleteBuildIsDefinitelyNotOnTheClasspath() {
        String out = lookup(project, "org.nowhere.Missing");
        assertTrue(out.contains(DEFINITIVE), out);
        assertTrue(out.contains("No class at all in package org.nowhere: the library that has it is not a dependency"), out);
        assertFalse(out.contains(INCOMPLETE), out);
    }

    @Test
    void unknownClassInAnUntrustedBuildMayBeMissing() throws IOException {
        Files.writeString(dir.resolve("settings.gradle"), "");

        String out = lookup(dir, "org.nowhere.Missing");
        assertTrue(out.contains(INCOMPLETE), out);
        assertTrue(out.contains("jnav trust"), out);
        assertTrue(out.contains("No class at all in package org.nowhere in the dependency list resolved so far."), out);
        assertFalse(out.contains(DEFINITIVE), out);
    }

    @Test
    void unknownClassInAPartialBuildMayBeMissing() throws IOException {
        TestBuilds.partialBuild(dir, "project :, configuration compileClasspath: Could not resolve org.x:y:1");

        String out = lookup(dir, "org.nowhere.Missing");
        assertTrue(out.contains(INCOMPLETE), out);
        assertTrue(out.contains("1 configuration(s) or module(s) could not be resolved, e.g. project :, configuration compileClasspath"), out);
        assertFalse(out.contains(DEFINITIVE), out);
    }

    @Test
    void unknownClassWithAnOutdatedListMayBeMissing() throws IOException {
        TestBuilds.build(dir);
        Files.writeString(dir.resolve("settings.gradle"), "rootProject.name = 'changed'\n");

        String out = lookup(dir, "org.nowhere.Missing");
        assertTrue(out.contains(INCOMPLETE), out);
        assertTrue(out.contains("using an outdated dependency list"), out);
        assertFalse(out.contains(DEFINITIVE), out);
    }

    @Test
    void queriesOfOnlyDotsOrDollarsGetANormalAnswer() {
        for (String query : new String[] {"$", "$$"}) {
            String out = lookup(project, query);
            assertTrue(out.startsWith("Nothing named '" + query + "' was found"), query + ": " + out);
        }
        for (String query : new String[] {".", ".."}) {
            String out = lookup(project, query);
            assertTrue(out.startsWith("Empty query. Examples: "), query + ": " + out);
        }
    }

    @Test
    void answerOverTheHardLimitIsCut() {
        String out = Lookup.cap("a line of an answer\n".repeat(2_000));
        assertTrue(out.length() <= Lookup.HARD_LIMIT, String.valueOf(out.length()));
        assertTrue(out.contains("... answer cut at 24000 characters."), out.substring(out.length() - 200));
        assertEquals("short", Lookup.cap("short"));
    }
}
