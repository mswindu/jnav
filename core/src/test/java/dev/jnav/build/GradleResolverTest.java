package dev.jnav.build;

import dev.jnav.TestBuilds;
import dev.jnav.build.FakeTool.Rule;
import dev.jnav.config.Trust;
import dev.jnav.util.Dirs;
import dev.jnav.util.Proc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Reading the files the init script writes (one {@code .tsv} per Gradle project). */
class GradleResolverTest {
    @TempDir
    Path dir;

    private Path file(String name) throws IOException {
        return Files.write(dir.resolve(name), new byte[0]);
    }

    private static String line(String... fields) {
        return String.join("\t", fields) + "\n";
    }

    @Test
    void jarsGetTheRankOfTheirBestConfigurationAndTheirSources() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        String core = file("core-1.jar").toString();
        String coreSources = file("core-1-sources.jar").toString();
        String junit = file("junit-5.jar").toString();
        String agent = file("agent-2.jar").toString();
        String extra = file("extra-3.jar").toString();
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", dir.toString())
                + line("RELEASE", "17")
                + line("CONF", "testCompileClasspath")
                + line("ART", "org.junit:junit:5", junit)
                + line("ART", "org.core:core:1", core)
                + line("CONF", "compileClasspath")
                + line("ART", "org.core:core:1", core)
                + line("CONF", "runtimeClasspath")
                + line("ART", "org.agent:agent:2", agent)
                + line("SRC", "org.core:core:1", coreSources));
        Files.writeString(out.resolve("_lib.tsv"), line("PROJECT", ":lib", dir.toString())
                + line("RELEASE", "1.8")
                + line("CONF", "integrationTestCompileClasspath")
                + line("ART", "org.extra:extra:3", extra));

        Resolution res = new Resolution();
        assertEquals(2, GradleResolver.parseOutput(out, res, dir));

        assertEquals(List.of(
                new Artifact("org.core:core:1", core, coreSources, Artifact.MAIN_COMPILE, "compileClasspath").withModules(List.of(0)),
                new Artifact("org.agent:agent:2", agent, null, Artifact.MAIN_RUNTIME, "runtimeClasspath").withModules(List.of(0)),
                new Artifact("org.junit:junit:5", junit, null, Artifact.TEST_COMPILE, "testCompileClasspath").withModules(List.of(0)),
                new Artifact("org.extra:extra:3", extra, null, Artifact.OTHER_COMPILE, "integrationTestCompileClasspath").withModules(List.of(1))),
                res.artifacts());
        assertEquals(List.of(17, 8), releases(res));
        assertEquals(List.of(), res.failures);
    }

    private List<String> folders(Resolution res, Path root) {
        return res.folders(root);
    }

    private List<Integer> releases(Resolution res) {
        return res.modules(dir).stream().map(ResolvedBuild.Module::javaRelease).toList();
    }

    /** By library, version -> positions of the modules, or null. */
    private static Map<String, List<Integer>> usedBy(Resolution res) {
        Map<String, List<Integer>> out = new TreeMap<>();
        for (Artifact a : res.artifacts()) out.put(a.coords().replaceFirst("^org\\.x:", ""), a.modules());
        return out;
    }

    /** One line of an artifact; its jar is made. */
    private String art(String coords) throws IOException {
        return line("ART", "org.x:" + coords, file(coords.replace(':', '-') + ".jar").toString());
    }

    /** The code of a module sees one version of a library: the one of its best classpath. */
    @Test
    void severalVersionsOfALibraryNameTheModulesThatSeeThem() throws IOException {
        Resolution res = parsed(dir,
                line("PROJECT", ":a", dir.resolve("a").toString()) + line("CONF", "compileClasspath") + art("lib:1") + art("one:1") + art("up:1")
                        + line("CONF", "runtimeClasspath") + art("lib:1") + art("up:2")
                        + line("CONF", "annotationProcessor") + art("lib:3") + art("tool:1"),
                line("PROJECT", ":b", dir.resolve("b").toString()) + line("CONF", "testCompileClasspath") + art("lib:2") + art("one:1")
                        + line("CONF", "annotationProcessor") + art("tool:2") + art("lib:1"),
                line("PROJECT", ":c", dir.resolve("c").toString()) + line("CONF", "compileClasspath") + art("lib:1"));
        assertEquals(Map.of("lib:1", List.of(0, 2), "lib:2", List.of(1), "lib:3", List.of(), "one:1", List.of(0, 1),
                "up:1", List.of(0), "up:2", List.of(), "tool:1", List.of(), "tool:2", List.of()), usedBy(res));
    }

    /** {@code files("x.jar")}, or a jar of a repository that another module takes with {@code files(configurations.y)}. */
    @Test
    void aJarNamedByFileNamesItsModulesToo() throws IOException {
        Path own = file("own.jar");
        String lib = file("lib-1.jar").toString();
        Resolution res = parsed(dir,
                line("PROJECT", ":a", dir.resolve("a").toString()) + line("CONF", "compileClasspath") + art("lib:1") + line("FILE", own.toString()),
                line("PROJECT", ":b", dir.resolve("b").toString()) + line("CONF", "compileClasspath") + line("FILE", lib));
        assertEquals(List.of(List.of(0, 1), List.of(0)), res.artifacts().stream().sorted(Comparator.comparing(Artifact::file)).map(Artifact::modules).toList());
    }

    /** Android: a classpath of its own for each variant and for the tests of each. */
    @Test
    void aModuleMaySeeTwoVersions() throws IOException {
        Resolution tests = parsed(dir, line("PROJECT", ":app", dir.toString()) + line("CONF", "debugAndroidTestCompileClasspath") + art("lib:2")
                + line("CONF", "debugCompileClasspath") + art("lib:1"));
        assertEquals(Map.of("lib:1", List.of(0), "lib:2", List.of()), usedBy(tests));
        Resolution flavors = parsed(dir, line("PROJECT", ":app", dir.toString()) + line("CONF", "latestDebugCompileClasspath") + art("lib:2")
                + line("CONF", "oldDebugCompileClasspath") + art("lib:1"));
        assertEquals(Map.of("lib:1", List.of(0), "lib:2", List.of(0)), usedBy(flavors), "a flavor is no test");
        Resolution res = parsed(dir, line("PROJECT", ":app", dir.toString()) + line("CONF", "debugCompileClasspath") + art("lib:1")
                + line("CONF", "releaseCompileClasspath") + art("lib:2"));
        assertEquals(Map.of("lib:1", List.of(0), "lib:2", List.of(0)), usedBy(res));
    }

    @Test
    void aModuleWithoutCodeIsMarked() throws IOException {
        String root = line("PROJECT", ":", dir.toString()) + line("RELEASE", "25") + line("EMPTY");
        String app = line("PROJECT", ":app", dir.resolve("app").toString());
        assertEquals(List.of(new ResolvedBuild.Module("", 25, true), new ResolvedBuild.Module("app", 17, false),
                new ResolvedBuild.Module("ui", null, false)), parsed(dir, root, app + line("RELEASE", "17"),
                line("PROJECT", ":ui", dir.resolve("ui").toString())).modules(dir));
    }

    @Test
    void filesThatAreNotExistingJarsAreSkipped() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", dir.toString())
                + line("CONF", "compileClasspath")
                + line("ART", "org.bom:bom:1", file("bom-1.pom").toString())
                + line("ART", "org.gone:gone:1", dir.resolve("gone-1.jar").toString())
                + line("ART", "org.dir:dir:1", Files.createDirectories(dir.resolve("classes.jar")).toString()));

        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res, dir);
        assertEquals(List.of(), res.artifacts());
    }

    /** A wrapper script of the project that fails as Gradle's does when services.gradle.org cannot be reached. */
    @Test
    void aFailedWrapperDownloadGivesTheHint() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        String error = "Exception in thread main java.net.UnknownHostException: services.gradle.org";
        Files.writeString(root.resolve("gradlew"), "#!/bin/sh\necho '" + error + "'\nexit 1\n");
        Files.writeString(root.resolve("gradlew.bat"), "@echo off\r\necho " + error + "\r\nexit /b 1\r\n");
        ResolvedBuild b = GradleResolver.resolve(new BuildRoot(root, BuildRoot.Kind.GRADLE), "key", dir.resolve("work"));
        assertFalse(b.usable());
        assertTrue(b.hint() != null && b.hint().contains("wrapper could not download Gradle"), String.valueOf(b.hint()));
    }

    @Test
    void theReasonIsTheExceptionOfTheWrapperNotItsStackTrace() {
        String reason = GradleResolver.gradleError(new Proc.Result(1, false, "Downloading https://h/gradle.zip\n\n"
                + "Exception in thread \"main\" java.net.ConnectException: Connection refused\n"
                + "\tat a.B.c(B.java:1)\n".repeat(9)));
        assertEquals("Exception in thread \"main\" java.net.ConnectException: Connection refused", reason);
    }

    @Test
    void failuresNameTheProjectAndConfiguration() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Files.writeString(out.resolve("_app.tsv"), line("PROJECT", ":app", dir.toString())
                + line("CONF", "compileClasspath")
                + line("FAIL", "compileClasspath", "Could not resolve org.x:y:1.")
                + line("FAIL", "compileClasspath", "Could not resolve org.x:y:1."));

        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res, dir);
        assertEquals(List.of("project :app, configuration compileClasspath: Could not resolve org.x:y:1."), res.failures);
    }

    /** What was searched: folders of the project that are not among these are not in the list. */
    @Test
    void theProjectsAreNamedByTheirFoldersInTheBuild() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Resolution res = parsed(root, line("PROJECT", ":", root.toString()), line("PROJECT", ":core:api", root.resolve("core/api").toString()),
                line("PROJECT", ":x", dir.resolve("x").toString()));
        assertEquals(List.of("", "core/api", "../x"), folders(res, root));
    }

    @Test
    void includedBuildsAreNamedByTheirFoldersToo() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Resolution res = parsed(root, line("PROJECT", ":", root.toString()) + line("INCLUDED", root.resolve("build-logic").toString())
                + line("INCLUDED", dir.resolve("side").toString()));
        assertEquals(List.of("build-logic", "../side"), res.includedBuilds(root));
    }

    /** From the run to the stored list, with the wrapper of the folder above: an included build mostly has none. */
    @Test
    void anIncludedBuildIsResolvedWithTheWrapperAboveIt() throws IOException {
        Path app = Files.createDirectories(dir.resolve("app"));
        Path lib = Files.createDirectories(app.resolve("lib"));
        Path work = dir.resolve("work");
        new FakeTool(dir.resolve("fake")).script(app.resolve(Dirs.isWindows() ? "gradlew.bat" : "gradlew"), Rule.writes("",
                work.resolve("out/1.tsv"), line("PROJECT", ":", lib.toString()) + line("INCLUDED", dir.resolve("side").toString())));
        Trust.add(app);
        try {
            ResolvedBuild b = GradleResolver.resolve(new BuildRoot(lib, BuildRoot.Kind.GRADLE), "key", work);
            assertEquals(List.of(""), b.folders(), String.valueOf(b.error()));
            assertEquals(List.of("../../side"), b.includedBuilds());
        } finally {
            Trust.remove(app);
        }
    }

    /** Then the build files tell which folders are not in the list. */
    @Test
    void withoutReportedProjectsTheyAreUnknown() {
        assertNull(new Resolution().modules(dir));
    }

    /** Gradle reports real paths, also when the project was opened through a link. */
    @Test
    void theFoldersAreFoundThroughALink() throws IOException {
        Path real = Files.createDirectories(dir.resolve("real/core")).getParent().toRealPath();
        Path link = link(real);
        assertEquals(List.of("core"), parsed(link, line("PROJECT", ":core", real.resolve("core").toString())).folders(link));
    }

    @Test
    void configurationsAreRankedFromMainCompileToOther() {
        assertEquals(Artifact.MAIN_COMPILE, GradleResolver.configurationRank("compileClasspath"));
        assertEquals(Artifact.MAIN_RUNTIME, GradleResolver.configurationRank("runtimeClasspath"));
        assertEquals(Artifact.TEST_COMPILE, GradleResolver.configurationRank("testCompileClasspath"));
        assertEquals(Artifact.TEST_RUNTIME, GradleResolver.configurationRank("testRuntimeClasspath"));
        assertEquals(Artifact.OTHER_COMPILE, GradleResolver.configurationRank("jmhCompileClasspath"));
        assertEquals(Artifact.OTHER_RUNTIME, GradleResolver.configurationRank("jmhRuntimeClasspath"));
        assertEquals(Artifact.OTHER, GradleResolver.configurationRank("annotationProcessor"));
    }

    @Test
    void aProjectOutsideTheBuildMakesTheListLocal() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Path out = Files.createDirectories(dir.resolve("out-outside"));
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", root.toString()));
        Files.writeString(out.resolve("lib.tsv"), line("PROJECT", ":lib", dir.resolve("lib").toString()));
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res, dir);
        assertTrue(GradleResolver.leavesRoot(res, root));
    }

    @Test
    void projectsInsideTheBuildKeepTheListShared() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Path out = Files.createDirectories(dir.resolve("out-inside"));
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", root.toString()));
        Files.writeString(out.resolve("sub.tsv"), line("PROJECT", ":sub", root.resolve("sub").toString()));
        Files.writeString(out.resolve("x.tsv"), line("PROJECT", ":x", root.resolve("x").toString()));
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res, dir);
        assertFalse(GradleResolver.leavesRoot(res, root));
    }

    @Test
    void aDirectoryThatOnlyStartsWithTheRootsNameIsOutside() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Path out = Files.createDirectories(dir.resolve("out-prefix"));
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", root.toString()));
        Files.writeString(out.resolve("app2.tsv"), line("PROJECT", ":app2", dir.resolve("app2").toString()));
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res, dir);
        assertTrue(GradleResolver.leavesRoot(res, root));
    }

    @Test
    void credentialsInFailuresAreHidden() throws IOException {
        Path out = Files.createDirectories(dir.resolve("secret-out"));
        Files.writeString(out.resolve("root.tsv"), "PROJECT\t:\t" + dir + "\n"
                + "FAIL\tcompileClasspath\tCould not get resource 'http://bob:S3cretPw@h/x.pom'\n");
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res, dir);
        assertTrue(res.failures.get(0).contains("'http://***@h/x.pom'"), res.failures.toString());
    }

    // ---- jars the build names by file ----

    private Path link(Path real) {
        Path link = dir.resolve("link");
        try {
            return Files.createSymbolicLink(link, real);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "cannot create links here: " + e);
            return link;
        }
    }

    /** Writes the files Gradle's projects would write; each text is one project. */
    private Resolution parsed(Path root, String... projects) throws IOException {
        Path out = Files.createTempDirectory(dir, "out");
        for (int i = 0; i < projects.length; i++) Files.writeString(out.resolve("p" + i + ".tsv"), projects[i]);
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res, root);
        return res;
    }

    @Test
    void aJarNamedByFileIsLabelledWithItsPathInTheBuild() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app/mod/libs")).getParent().getParent();
        String one = Files.write(root.resolve("mod/libs/one.jar"), new byte[0]).toString();
        String shared = file("shared.jar").toString();
        Resolution res = parsed(root, line("PROJECT", ":mod", root.resolve("mod").toString())
                + line("CONF", "testCompileClasspath") + line("FILE", one)
                + line("CONF", "compileClasspath") + line("FILE", one)
                + line("CONF", "runtimeClasspath") + line("FILE", shared));
        assertEquals(List.of(
                new Artifact("mod/libs/one.jar", one, null, Artifact.MAIN_COMPILE, "compileClasspath", true).withModules(List.of(0)),
                new Artifact("shared.jar", shared, null, Artifact.MAIN_RUNTIME, "runtimeClasspath", true).withModules(List.of(0))),
                res.artifacts());
        assertEquals(List.of(), res.failures);
    }

    /** On macOS the temporary directory is a link, and Gradle reports the path behind it. */
    @Test
    void theLabelIsThePathInTheBuildAlsoWhenTheBuildIsOpenedThroughALink() throws IOException {
        Path real = Files.createDirectories(dir.resolve("real/libs")).getParent().toRealPath();
        Path link = link(real);
        Resolution res = parsed(link, line("CONF", "compileClasspath") + line("FILE", real.resolve("libs/one.jar").toString()));
        assertEquals(List.of("libs/one.jar"), res.artifacts().stream().map(Artifact::coords).toList());
    }

    @Test
    void aJarNamedByFileStaysOnTheListWhenItDoesNotExist() throws IOException {
        String gone = dir.resolve("build/gen/client.jar").toString();
        Resolution res = parsed(dir, line("CONF", "compileClasspath") + line("FILE", gone)
                + line("CONF", "runtimeClasspath") + line("FILE", gone));
        assertEquals(List.of(new Artifact("build/gen/client.jar", gone, null, Artifact.MAIN_COMPILE, "compileClasspath", true)),
                res.artifacts());
        assertEquals(List.of(), res.failures);
    }

    @Test
    void theJarOfAProjectOfTheBuildIsNotADependency() throws IOException {
        String built = file("app.jar").toString();
        String unbuilt = dir.resolve("lib/build/libs/lib.jar").toString();
        String other = file("other.jar").toString();
        Resolution res = parsed(dir, line("CONF", "testCompileClasspath") + line("FILE", built) + line("FILE", unbuilt)
                        + line("FILE", other) + line("OWN", built),
                line("OWN", unbuilt)); // a project read after the one that names its jar
        assertEquals(List.of("other.jar"), res.artifacts().stream().map(Artifact::coords).toList());
    }

    /** {@code compileOnly files(configurations.shade)}: the jars of a configuration, named by file in another. */
    @Test
    void aJarOfARepositoryNamedByFileKeepsItsCoordinates() throws IOException {
        String first = file("first.jar").toString();
        String second = file("second.jar").toString();
        Resolution res = parsed(dir, line("CONF", "compileClasspath") + line("FILE", first)
                + line("CONF", "runtimeClasspath") + line("ART", "g:first:1", first) + line("ART", "g:second:1", second)
                + line("CONF", "testCompileClasspath") + line("FILE", second)
                + line("SRC", "g:first:1", file("first-sources.jar").toString()));
        assertEquals(List.of(
                new Artifact("g:first:1", first, dir.resolve("first-sources.jar").toString(), Artifact.MAIN_COMPILE, "compileClasspath"),
                new Artifact("g:second:1", second, null, Artifact.MAIN_RUNTIME, "runtimeClasspath")), res.artifacts());
    }

    /** The files have numbers for names ({@code :a:b} and {@code :a_b} once shared one), but the order decides which jar wins. */
    @Test
    void projectsAreReadInTheOrderOfTheirPaths() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        List<String> paths = List.of(":b", ":", ":a_b", ":a:b", ":a");
        for (int i = 0; i < paths.size(); i++) {
            String name = "of" + paths.get(i).replace(':', '-');
            Files.writeString(out.resolve(i + ".tsv"), line("PROJECT", paths.get(i), dir.toString()) + line("CONF", "compileClasspath")
                    + line("ART", "g:" + name + ":1", file(name + ".jar").toString()));
        }
        Resolution res = new Resolution();
        assertEquals(5, GradleResolver.parseOutput(out, res, dir));
        assertEquals(List.of("g:of-:1", "g:of-a:1", "g:of-a-b:1", "g:of-a_b:1", "g:of-b:1"), res.artifacts().stream().map(Artifact::coords).toList());
    }

    /** Of two jars with the same class the compiler takes the first one. */
    @Test
    void theOrderOfTheClasspathIsKept() throws IOException {
        Resolution res = parsed(dir, line("CONF", "compileClasspath") + line("FILE", file("z.jar").toString())
                + line("ART", "g:m:1", file("m.jar").toString()) + line("FILE", file("a.jar").toString()));
        assertEquals(List.of("z.jar", "g:m:1", "a.jar"), res.artifacts().stream().map(Artifact::coords).toList());
    }

    @Test
    void filesThatHoldNoClassesOfALibraryAreSkipped() throws IOException {
        Path classes = Files.createDirectories(dir.resolve("build/classes/java/main"));
        Resolution res = parsed(dir, line("CONF", "compileClasspath") + line("FILE", classes.toString())
                + line("FILE", file("x-sources.jar").toString()) + line("FILE", file("x-javadoc.jar").toString())
                + line("FILE", file("native.dll").toString()) + line("FILE", file("X.JAR").toString()));
        assertEquals(List.of("X.JAR"), res.artifacts().stream().map(Artifact::coords).toList());
    }

    // ---- a run that Gradle does not finish as it should ----

    private FakeTool gradle;

    /** Resolves a project whose wrapper is a fake with these rules; the project must stay as it was. */
    private ResolvedBuild resolve(Rule... rules) throws IOException {
        Path root = Files.createDirectories(dir.resolve("project"));
        Files.writeString(root.resolve("settings.gradle"), "");
        gradle = new FakeTool(dir.resolve("fake"));
        gradle.script(root.resolve(Dirs.isWindows() ? "gradlew.bat" : "gradlew"), rules);
        Map<String, String> before = TestBuilds.files(root);
        ResolvedBuild b = GradleResolver.resolve(new BuildRoot(root, BuildRoot.Kind.GRADLE), "key", dir.resolve("work"));
        assertEquals(before, TestBuilds.files(root), "jnav changed the project");
        return b;
    }

    private Path projectFile() {
        return dir.resolve("work/out/root.tsv");
    }

    private String jars(String... names) throws IOException {
        StringBuilder sb = new StringBuilder(line("PROJECT", ":") + line("CONF", "compileClasspath"));
        for (String n : names) sb.append(line("ART", "g:" + n + ":1", file(n + "-1.jar").toString()));
        return sb.toString();
    }

    private static List<String> coords(ResolvedBuild b) {
        return b.artifacts().stream().map(Artifact::coords).toList();
    }

    private static final String NO_TOOLCHAIN = line("FAIL", "compileClasspath",
            "Cannot find a Java installation on your machine matching this tasks requirements: {languageVersion=11}");

    @Test
    void gradleWithoutTheConfigurationCacheOptionIsRunWithoutIt() throws IOException {
        ResolvedBuild b = resolve(
                Rule.fails("--no-configuration-cache", "\nFAILURE: Build failed with an exception.\n\n* What went wrong:\n"
                        + "Problem configuring task ':jnavDeps' from command line.\n> Unknown command-line option '--no-configuration-cache'.\n"),
                Rule.writes("", projectFile(), jars("lib")));
        assertEquals(List.of("g:lib:1"), coords(b));
        assertEquals(List.of(), b.failures());
        assertEquals(2, gradle.calls().size(), gradle.calls().toString());
    }

    /** A build may be set up to send a report of every run (Develocity): what jnav runs must not. */
    @Test
    void noRunOfGradlePublishesABuildScan() throws IOException {
        resolve(Rule.fails("--no-configuration-cache", "> Unknown command-line option '--no-configuration-cache'.\n"),
                Rule.writes("", projectFile(), jars() + NO_TOOLCHAIN));
        assertEquals(4, gradle.calls().size(), gradle.calls().toString()); // each of the two attempts without the option too
        for (String call : gradle.calls()) assertTrue(call.contains("--no-scan"), call);
    }

    /** Gradle refuses {@code --no-configuration-cache} in a project that turned Isolated Projects on. */
    @Test
    void everyRunOfGradleTurnsIsolatedProjectsOff() throws IOException {
        resolve(Rule.fails("--no-configuration-cache", "> Unknown command-line option '--no-configuration-cache'.\n"),
                Rule.writes("", projectFile(), jars("lib")));
        assertEquals(2, gradle.calls().size(), gradle.calls().toString());
        for (String call : gradle.calls()) {
            assertTrue(call.contains("-Dorg.gradle.isolated-projects=false"), call);
            assertTrue(call.contains("-Dorg.gradle.unsafe.isolated-projects=false"), call); // the name in older versions
        }
    }

    @Test
    void withoutTheJdkOfTheToolchainTheListIsReadForItsVersion() throws IOException {
        ResolvedBuild b = resolve(
                Rule.writes("-PjnavJvm=" + Runtime.version().feature(), projectFile(), jars("lib")),
                Rule.writes("", projectFile(), jars() + NO_TOOLCHAIN));
        assertEquals(List.of("g:lib:1"), coords(b));
        assertEquals(List.of(), b.failures());
        assertTrue(b.notes().stream().anyMatch(n -> n.contains("toolchain JDK is not installed")), b.notes().toString());
    }

    @Test
    void aSecondRunThatMissesTheToolchainTooIsNotTaken() throws IOException {
        ResolvedBuild b = resolve(
                Rule.writes("-PjnavJvm=", projectFile(), jars() + line("FAIL", "compileClasspath", "No matching toolchains found")),
                Rule.writes("", projectFile(), jars() + NO_TOOLCHAIN));
        assertEquals(2, gradle.calls().size(), gradle.calls().toString());
        assertTrue(b.failures().get(0).contains("languageVersion=11"), b.failures().toString());
        assertTrue(b.hint().contains("(toolchain) is not installed"), b.hint());
        assertEquals(List.of(), b.notes());
    }

    @Test
    void whatIsLeftToFixWithoutTheToolchainIsReported() throws IOException {
        ResolvedBuild b = resolve(
                Rule.writes("-PjnavJvm=", projectFile(), jars() + line("FAIL", "compileClasspath", "Could not GET 'https://repo.example/x.pom'. Connection refused")),
                Rule.writes("", projectFile(), jars() + NO_TOOLCHAIN));
        assertTrue(b.failures().get(0).contains("Connection refused"), b.failures().toString());
        assertTrue(b.hint().contains("could not reach a repository"), b.hint());
    }

    @Test
    void theJarsOfAFailedRunAreKeptAndTheListIsIncomplete() throws IOException {
        ResolvedBuild b = resolve(new Rule("", Map.of(projectFile(), jars("lib")),
                "FAILURE: Build failed with an exception.\n\n* What went wrong:\nA problem occurred evaluating project ':app'.\n\n* Try:\n> Run with --stacktrace\n", 1));
        assertEquals(List.of("g:lib:1"), coords(b));
        assertTrue(b.partial() && b.usable(), b.toString());
        assertEquals(List.of("Gradle finished with errors: A problem occurred evaluating project ':app'."), b.failures());
    }

    @Test
    void theReasonIsWhatGradleSaysWentWrongOrItsLastLines() {
        assertEquals("Could not compile settings file.", GradleResolver.gradleError(
                new Proc.Result(1, false, "x\n* What went wrong:\nCould not compile settings file.\n* Try:\nsomething")));
        assertEquals("two | three", GradleResolver.gradleError(new Proc.Result(1, false, "two\n\nthree\n")));
        assertEquals("exit code 7", GradleResolver.gradleError(new Proc.Result(7, false, "")));
    }
}
