package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.index.ZipsAccess;
import dev.jnav.source.DecompilerAccess;
import dev.jnav.util.Deadline;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Lookups in projects with dependency jars (JDK-only lookups are in {@link ResolverLookupTest}). */
class LookupDepsTest {
    private static final String DEFINITIVE = "there is no such class on the project's classpath";
    private static final String INCOMPLETE = "results may be incomplete";
    private static final String TEST_ONLY = "test classpath only: NOT available to main code";

    /**
     * Jars shared by all tests, and a complete build "project" that uses them. Other builds may use the same jars:
     * a jar container is shared by the whole process, but each workspace names only its own builds and coordinates.
     * A copy is needed for other coordinates of the same jar in one workspace: there one file is one jar, whatever
     * coordinates its builds give it.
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
    void closeJars() throws InterruptedException {
        DecompilerAccess.reset();
        ZipsAccess.closeAll();
    }

    private static String lookup(Path start, String query) {
        return lookup(new Workspace(start, false), query);
    }

    private static String lookup(Workspace ws, String query) {
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.CLI);
    }

    private static Workspace indexed(Path start) {
        Workspace ws = new Workspace(start, false);
        ws.index(Duration.ofSeconds(10));
        return ws;
    }

    @Test
    void classFromAJarShowsItsCodeAndTheArtifact() {
        String out = lookup(project, "Greeter");
        assertTrue(out.startsWith("public class Greeter"), out);
        assertTrue(out.contains("From: org.lib:lib:1.0 (build: project)\n"), out);
        assertTrue(out.contains("Code: source (sources.jar)"), out);
        assertTrue(out.contains("public String hello(String name)"), out);
        assertTrue(out.contains("public static class Inner"), out);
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
    void privateMembersAreListedOnlyWhenAllMembersAreAsked() throws IOException {
        StringBuilder big = new StringBuilder("package org.big; public class Big { private int secret() { return 7; }\n");
        for (int i = 0; i < 100; i++) big.append("public int answer").append(i).append("() { return secret() * ").append(i).append("; }\n");
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), "big-1.0", Map.of("org/big/Big.java", big + "}"));
        TestBuilds.build(dir.resolve("big-project"), TestBuilds.mainDep("org.big:big:1.0", jar));
        Workspace ws = new Workspace(dir.resolve("big-project"), false);
        String publicOnly = Lookup.run(ws.index(Duration.ofSeconds(10)), ws, "org.big.Big", false, Style.CLI);
        String all = Lookup.run(ws.index(Duration.ofSeconds(10)), ws, "org.big.Big", true, Style.CLI);
        assertFalse(publicOnly.contains("secret()"), publicOnly);
        assertTrue(publicOnly.contains("(public and protected members; private ones with --all)"), publicOnly);
        assertTrue(all.contains("private int secret()"), all);
    }

    /** A builder as in Spring AI 2: everything callable on it is declared in its supertypes. */
    private Path projectWithInheritedBuilder() throws IOException {
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), "opts-1.0", Map.of(
                "org/opts/Options.java", """
                        package org.opts;
                        public class Options {
                            public interface Settings<B> {
                                B model(String model);
                                B topK(int topK);
                                static void check() {}
                            }
                            public abstract static class Base<B> implements Settings<B> {
                                public abstract B model(String model);
                                protected B self() { return null; }
                                void internal() {}
                                private void secret() {}
                            }
                            public static class Builder extends Base<Builder> {
                                public Builder model(String model) { return this; }
                                public Builder topK(int topK) { return this; }
                            }
                            public static class Empty extends Builder {}
                        }
                        """,
                "org/opts/OptionsException.java", "package org.opts; public class OptionsException extends RuntimeException {}"));
        Path start = dir.resolve("opts-project");
        TestBuilds.build(start, TestBuilds.mainDep("org.opts:opts:1.0", jar));
        return start;
    }

    @Test
    void classWithoutItsOwnMethodsListsTheInheritedOnesByClass() throws IOException {
        String out = lookup(projectWithInheritedBuilder(), "Options.Empty");
        assertTrue(out.contains("Methods: none of its own, inherited (3):"), out);
        int builder = out.indexOf("  From org.opts.Options.Builder:");
        int base = out.indexOf("  From org.opts.Options.Base:");
        assertTrue(builder > 0 && base > builder, out);
        assertTrue(out.substring(builder, base).contains("topK(int"), out);
        assertTrue(out.substring(base).contains("self()"), out);
        // overridden ones once, where they are implemented; an interface left without methods is not named
        assertEquals(1, out.split("model\\(", -1).length - 1, out);
        assertFalse(out.contains("From org.opts.Options.Settings"), out);
        // not inherited: static interface methods, package-private and private ones
        assertFalse(out.contains("check()") || out.contains("internal()") || out.contains("secret()"), out);
        assertTrue(out.contains("Next: jnav lookup \"org.opts.Options.Empty."), out);
        assertFalse(out.contains("Inherited members are not listed"), out);
    }

    @Test
    void classWithItsOwnMethodsOnlyNamesTheSupertypes() throws IOException {
        String out = lookup(projectWithInheritedBuilder(), "Options.Builder");
        assertFalse(out.contains("inherited ("), out);
        assertTrue(out.contains("Inherited members are not listed; see the supertypes: org.opts.Options.Base"), out);
    }

    @Test
    void methodsInheritedFromTheJdkAreNotListed() throws IOException {
        String out = lookup(projectWithInheritedBuilder(), "OptionsException");
        assertFalse(out.contains("getMessage"), out);
        assertTrue(out.contains("Inherited members are not listed; see the supertypes: java.lang.RuntimeException"), out);
    }

    @Test
    void unknownMemberOfAClassWithoutItsOwnMethodsNamesTheInheritedOnes() throws IOException {
        String out = lookup(projectWithInheritedBuilder(), "Options.Empty.from");
        assertTrue(out.contains("has no member 'from'"), out);
        assertTrue(out.contains("Its methods: model, topK\n"), out);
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
        Path lib2 = Files.copy(lib, Files.createDirectories(dir.resolve("repo")).resolve("lib-2.0.jar"));
        TestBuilds.build(dir.resolve("ws/one"), TestBuilds.mainDep("org.lib:lib:1.0", lib));
        Path two = dir.resolve("ws/two");
        TestBuilds.build(two, TestBuilds.mainDep("org.lib:lib:2.0", lib2));
        // another project with the same jar, open in the same process before
        Path three = dir.resolve("three");
        TestBuilds.build(three, TestBuilds.mainDep("org.lib:lib:2.0", lib2));
        indexed(three);

        String out = lookup(dir.resolve("ws"), "org.lib.Greeter");
        assertTrue(out.contains("NOTE: the builds of this workspace use different versions of this library. Shown: org.lib:lib:1.0."), out);
        assertTrue(out.contains("Other: org.lib:lib:2.0 (build: two)."), out);
        assertTrue(out.contains("pass project_dir with its directory: " + two + "\n"), out);
        assertFalse(out.contains(three.toString()), out);
    }

    @Test
    void anotherArtifactWithTheSameClassIsNamed() throws IOException {
        Path fork = Files.copy(lib, Files.createDirectories(dir.resolve("repo")).resolve("greeter-fork-1.0.jar"));
        Path build = dir.resolve("build");
        TestBuilds.build(build, TestBuilds.mainDep("org.lib:lib:1.0", lib), TestBuilds.mainDep("org.fork:greeter-fork:1.0", fork));

        String out = lookup(build, "org.lib.Greeter");
        assertTrue(out.contains("From: org.lib:lib:1.0 (build: build)\n"), out);
        assertTrue(out.contains("Also in: org.fork:greeter-fork:1.0"), out);
        assertFalse(out.contains("different versions"), out);
    }

    @Test
    void jarOnlyInTestScopeIsMarked() {
        String out = lookup(project, "org.testonly.Fixture");
        assertTrue(out.contains("From: org.testonly:testlib:1.0 (build: project) [" + TEST_ONLY + "]"), out);
    }

    @Test
    void projectsInOneProcessDoNotSeeEachOthersBuilds() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        Path a = dir.resolve("projA");
        Path b = dir.resolve("projB");
        TestBuilds.build(a, TestBuilds.testDep(TestBuilds.TOOL, x));
        TestBuilds.build(b, TestBuilds.mainDep(TestBuilds.TOOL, x));
        Workspace wa = indexed(a);
        Workspace wb = indexed(b);

        String cls = lookup(wa, "org.x.Tool");
        assertTrue(cls.contains("From: org.x:x:1 (build: projA) [" + TEST_ONLY + "]\n"), cls);
        String method = lookup(wa, "org.x.Tool.run");
        assertTrue(method.contains("From: org.x:x:1 (build: projA) [" + TEST_ONLY + "]\n"), method);
        String resource = SourceOp.run(wa.index(Duration.ofSeconds(10)), wa, "META-INF/x.properties", null, null, null, null, Style.CLI);
        assertTrue(resource.contains("== META-INF/x.properties  (org.x:x:1 (build: projA) [" + TEST_ONLY + "])\n"), resource);
        for (String out : new String[] {cls, method, resource}) assertFalse(out.contains("projB"), out);

        String other = lookup(wb, "org.x.Tool");
        assertTrue(other.contains("From: org.x:x:1 (build: projB)\n"), other);
        assertFalse(other.contains("projA"), other);
    }

    @Test
    void topFolderMarksTheScopePerRepoAndProjectDirOfARepoShowsOnlyItsBuild() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        Path specs = dir.resolve("specs");
        TestBuilds.build(specs.resolve("one"), TestBuilds.testDep(TestBuilds.TOOL, x));
        TestBuilds.build(specs.resolve("two"), TestBuilds.mainDep(TestBuilds.TOOL, x));

        // the server's warmup opens the top folder first, then the agent passes project_dir of a repository
        String top = lookup(indexed(specs), "org.x.Tool");
        assertTrue(top.contains("From: org.x:x:1 (build: one, two) [in one: " + TEST_ONLY + "]\n"), top);
        String repo = lookup(specs.resolve("one"), "org.x.Tool");
        assertTrue(repo.contains("From: org.x:x:1 (build: one) [" + TEST_ONLY + "]\n"), repo);
    }

    @Test
    void projectDirOfAModuleDoesNotRenameTheBuildForTheTopFolder() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        Path specs = dir.resolve("specs");
        Path one = specs.resolve("repos/one");
        Path module = Files.createDirectories(one.resolve("mod-a"));
        // before the build is stored: the cache key is a hash of all build files
        Files.writeString(module.resolve("build.gradle"), "");
        TestBuilds.build(one, TestBuilds.testDep(TestBuilds.TOOL, x));
        TestBuilds.build(specs.resolve("repos/two"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        String expectedTop = "From: org.x:x:1 (build: repos/one, repos/two) [in repos/one: " + TEST_ONLY + "]\n";

        Workspace top = indexed(specs);
        String before = lookup(top, "org.x.Tool");
        assertTrue(before.contains(expectedTop), before);

        String mod = lookup(module, "org.x.Tool");
        assertTrue(mod.contains("From: org.x:x:1 (build: one) [" + TEST_ONLY + "]\n"), mod);
        String after = lookup(top, "org.x.Tool");
        assertTrue(after.contains(expectedTop), after);
    }

    /** One jar file known under other coordinates, as a Maven system-scope dependency can be. */
    private Path sharedFile() throws IOException {
        return TestBuilds.jarWithSources(Files.createDirectories(dir.resolve("lib")), "tool",
                Map.of("org/t/Tool.java", "package org.t; public class Tool {}"));
    }

    @Test
    void sameJarFileUnderOtherCoordinatesInAnotherProjectShowsItsOwn() throws IOException {
        Path jar = sharedFile();
        Path a = dir.resolve("projA");
        Path b = dir.resolve("projB");
        TestBuilds.build(a, TestBuilds.mainDep("com.a:tool:1", jar));
        TestBuilds.build(b, TestBuilds.mainDep("com.b:tool:2", jar));
        Workspace wa = indexed(a);
        Workspace wb = indexed(b);

        String outA = lookup(wa, "org.t.Tool");
        assertTrue(outA.contains("From: com.a:tool:1 (build: projA)\n"), outA);
        String outB = lookup(wb, "org.t.Tool");
        assertTrue(outB.contains("From: com.b:tool:2 (build: projB)\n"), outB);
    }

    @Test
    void sameJarFileUnderOtherCoordinatesInOneWorkspaceIsOneJar() throws IOException {
        Path jar = sharedFile();
        TestBuilds.build(dir.resolve("ws/one"), TestBuilds.mainDep("com.a:tool:1", jar));
        TestBuilds.build(dir.resolve("ws/two"), TestBuilds.mainDep("com.b:tool:2", jar));

        String out = lookup(dir.resolve("ws"), "org.t.Tool");
        assertTrue(out.contains("From: com.a:tool:1 (build: one, two)\n"), out);
        assertFalse(out.contains("Also in:"), out);
    }

    @Test
    void sameJarFileUnderTwoVersionsInOneWorkspaceIsNotTwoVersions() throws IOException {
        Path jar = sharedFile();
        TestBuilds.build(dir.resolve("ws/one"), TestBuilds.mainDep("com.a:tool:1", jar));
        TestBuilds.build(dir.resolve("ws/two"), TestBuilds.mainDep("com.a:tool:2", jar));

        String out = lookup(dir.resolve("ws"), "org.t.Tool");
        assertTrue(out.contains("From: com.a:tool:1 (build: one, two)\n"), out);
        assertFalse(out.contains("different versions"), out);
        assertFalse(out.contains("project_dir"), out);
    }

    @Test
    void sourcesGivenByAnotherBuildOfTheSameJarAreUsed() throws IOException {
        String src = "package org.s; public class Svc { public int id() { return 7; } }";
        // no sources next to the jar: only the second build knows where they are
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("lib/a/b")), "svc", Map.of("org/s/Svc.java", src));
        Path sources = TestBuilds.jarWithSources(Files.createDirectories(dir.resolve("elsewhere")), "svc-src",
                Map.of("org/s/Svc.java", src)).resolveSibling("svc-src-sources.jar");
        TestBuilds.build(dir.resolve("ws/one"), TestBuilds.mainDep("org.s:svc:1", jar));
        TestBuilds.build(dir.resolve("ws/two"),
                new Artifact("org.s:svc:1", jar.toString(), sources.toString(), Artifact.MAIN_COMPILE, "compileClasspath"));

        String out = lookup(dir.resolve("ws"), "org.s.Svc");
        assertTrue(out.contains("Code: source (sources.jar)"), out);
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) n++;
        return n;
    }

    @Test
    void overloadsOfSeveralClassesWithoutSourcesStayWithinTheBudget() throws Exception {
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), "over-1", Map.of(
                "org/o/Base.java", "package org.o; public class Base { public void m(String s) {} }",
                "org/o/Sub.java", "package org.o; public class Sub extends Base { public void m(int i) {} public void m(long l) {} }"));
        TestBuilds.build(dir.resolve("p"), TestBuilds.mainDep("org.o:over:1", jar));
        Workspace ws = new Workspace(dir.resolve("p"), false);
        ws.index(Duration.ofSeconds(10));
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        DecompilerAccess.use((label, top) -> {
            runs.incrementAndGet();
            release.await(20, TimeUnit.SECONDS);
            return "class X {}";
        });
        try {
            long t0 = System.nanoTime();
            String out = Deadline.call(t0 + Duration.ofMillis(300).toNanos(),
                    () -> Lookup.run(ws.index(Duration.ZERO), ws, "org.o.Sub.m", false, Style.CLI));
            double took = (System.nanoTime() - t0) / 1e9;
            assertTrue(took < 1.3, "the call took " + took + " s");
            assertTrue(out.contains("public void m(int)") && out.contains("public void m(long)") && out.contains("public void m(String)"), out);
            // explained once per class (Sub, Base), the second overload of Sub refers to it
            assertEquals(2, count(out, "(no sources; the code is still being decompiled: repeat this call in a minute"), out);
            assertEquals(1, count(out, "(code still being decompiled, see above)"), out);
            // one run per class; the second may still be starting on its own thread when the call has answered
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (runs.get() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(2, runs.get());
        } finally {
            release.countDown();
        }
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
                "<project><parent><groupId>t</groupId><artifactId>app</artifactId><version>1</version></parent><artifactId>core</artifactId></project>");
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
        TestBuilds.settingsGradle(dir, "");

        String out = lookup(dir, "org.nowhere.Missing");
        assertTrue(out.contains(INCOMPLETE), out);
        assertTrue(out.contains("jnav init \""), out);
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
        TestBuilds.settingsGradle(dir, "rootProject.name = 'changed'\n");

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
        assertTrue(out.contains(" of 40000 characters shown."), out.substring(out.length() - 200));
        assertEquals("short", Lookup.cap("short"));
    }
}
