package dev.jnav.build;

import dev.jnav.config.MavenConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The cache key of a build does not depend on where the build lies: a git worktree or a clone with the same build
 * files shares the cached jar list, unless the build files point outside the build, where the copies may differ.
 */
class SharedCacheKeyTest {
    @TempDir
    Path dir;

    @AfterEach
    void cleanUp() throws IOException {
        Files.deleteIfExists(MavenConfig.file());
    }

    private static final String POM = """
            <project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>app</artifactId><version>1</version>
            %s</project>
            """;

    /** Writes the files (relative path → content) into {@code root}; Maven if there is a pom.xml at the root. */
    private static BuildRoot build(Path root, Map<String, String> files) throws IOException {
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = root.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
        }
        Files.createDirectories(root);
        return new BuildRoot(root, Files.isRegularFile(root.resolve("pom.xml")) ? BuildRoot.Kind.MAVEN : BuildRoot.Kind.GRADLE);
    }

    private String key(String where, Map<String, String> files) throws IOException {
        return BuildInputs.key(build(dir.resolve(where), files));
    }

    @Test
    void sameGradleFilesInAnotherDirectoryGiveTheSameKey() throws IOException {
        Map<String, String> files = Map.of(
                "settings.gradle", "rootProject.name = 'app'\ninclude 'sub'\n",
                "build.gradle", "plugins { id 'java' }\ndependencies { implementation libs.guava }\n",
                "gradle/libs.versions.toml", "[libraries]\nguava = 'com.google.guava:guava:33.0.0-jre'\n",
                "sub/build.gradle", "dependencies { implementation files(\"../libs/x.jar\") }\n");
        String a = key("p1/app", files);
        assertEquals(a, key("p2/app", files));
        assertEquals(a, key("p1/app", files));
    }

    @Test
    void sameMavenFilesWithSettingsInsideTheProjectGiveTheSameKeyAndSetup() throws IOException {
        Map<String, String> files = Map.of(
                "pom.xml", POM.formatted("<packaging>pom</packaging><modules><module>sub</module></modules>"),
                "sub/pom.xml", "<project><parent><groupId>g</groupId><artifactId>app</artifactId><version>1</version>"
                        + "<relativePath>../pom.xml</relativePath></parent><artifactId>sub</artifactId></project>",
                ".mvn/maven.config", "-s\n.mvn/settings.xml\n-gs\n.mvn/global.xml\n-Dmaven.repo.local=.m2/repo\n",
                ".mvn/settings.xml", "<settings/>",
                ".mvn/global.xml", "<settings/>");
        BuildRoot a = build(dir.resolve("p1/app"), files);
        BuildRoot b = build(dir.resolve("p2/app"), files);
        assertEquals(MavenSetup.detect(a.dir()).fingerprint(), MavenSetup.detect(b.dir()).fingerprint());
        assertEquals(BuildInputs.key(a), BuildInputs.key(b));
    }

    @Test
    void mavenSetupWithAnEmptyMvnDirectoryDoesNotDependOnThePath() throws IOException {
        Map<String, String> files = Map.of("pom.xml", POM.formatted(""), ".mvn/jvm.config", "-Xmx1g\n");
        BuildRoot a = build(dir.resolve("p1/app"), files);
        BuildRoot b = build(dir.resolve("p2/app"), files);
        assertEquals(MavenSetup.detect(a.dir()).fingerprint(), MavenSetup.detect(b.dir()).fingerprint());
    }

    @Test
    void differentBuildFilesGiveDifferentKeys() throws IOException {
        assertNotEquals(key("p1/app", Map.of("settings.gradle", "", "build.gradle", "// a")),
                key("p2/app", Map.of("settings.gradle", "", "build.gradle", "// b")));
        assertNotEquals(key("p1/m", Map.of("pom.xml", POM.formatted("<name>a</name>"))),
                key("p2/m", Map.of("pom.xml", POM.formatted("<name>b</name>"))));
    }

    @Test
    void settingsOutsideTheProjectAreTheSameFileForSiblingsOnly() throws IOException {
        Map<String, String> files = Map.of("pom.xml", POM.formatted(""), ".mvn/maven.config", "-s\n../settings.xml\n");
        Files.createDirectories(dir.resolve("p"));
        Files.writeString(dir.resolve("p/settings.xml"), "<settings/>");
        assertEquals(key("p/app", files), key("p/wt", files));

        for (String parent : List.of("p1", "p2")) {
            Files.createDirectories(dir.resolve(parent));
            Files.writeString(dir.resolve(parent).resolve("settings.xml"), "<settings/>");
        }
        assertNotEquals(key("p1/app", files), key("p2/app", files));
    }

    /** One construct per case: the build files point outside the build at a path that can be computed. */
    static Stream<Map<String, String>> outsideReferences() {
        String gradle = "rootProject.name = 'app'\n";
        return Stream.of(
                Map.of("settings.gradle", gradle + "includeBuild(\"../lib\")\n"),
                Map.of("settings.gradle", gradle + "includeBuild(\"..\")\n"),
                Map.of("settings.gradle", gradle, "build.gradle", "dependencies { implementation files(\"..\\\\lib\\\\x.jar\") }\n"),
                Map.of("settings.gradle", gradle, "build.gradle", "apply from: '../common.gradle'\n"),
                Map.of("settings.gradle", gradle, "buildSrc/src/main/groovy/conv.gradle", "def shared = file('../shared')\n"),
                Map.of("settings.gradle.kts", "versionCatalogs { create(\"libs\") { from(files(\"../gradle/libs.versions.toml\")) } }\n"),
                Map.of("settings.gradle", gradle, "build.gradle", "def x = \"$rootDir/../x\"\n"),
                Map.of("settings.gradle", gradle, "build.gradle", "def x = \"${rootDir}/../x\"\n"),
                // paths from the root written in a subproject's script
                Map.of("settings.gradle", gradle, "sub/build.gradle", "dependencies { implementation files(new File(rootDir, '../libs/a.jar')) }\n"),
                Map.of("settings.gradle", gradle, "sub/build.gradle", "def x = rootProject.file('../x')\n"),
                Map.of("pom.xml", POM.formatted("<modules><module>../x</module></modules>")),
                Map.of("pom.xml", POM.formatted("<parent><groupId>g</groupId><artifactId>p</artifactId><version>1</version>"
                        + "<relativePath>../parent/pom.xml</relativePath></parent>")),
                Map.of("pom.xml", POM.formatted("<dependencies><dependency><groupId>x</groupId><artifactId>x</artifactId>"
                        + "<version>1</version><scope>system</scope><systemPath>${project.basedir}/../x.jar</systemPath>"
                        + "</dependency></dependencies>")),
                Map.of("pom.xml", POM.formatted(""), ".mvn/maven.config", "-s\n../s.xml\n"));
    }

    @ParameterizedTest
    @MethodSource("outsideReferences")
    void aPathOutsideTheBuildIsPartOfTheKey(Map<String, String> files) throws IOException {
        assertEquals(key("p/app", files), key("p/wt", files), "siblings point at the same path: " + files);
        assertNotEquals(key("p1/app", files), key("p2/app", files), "different parents, different targets: " + files);
    }

    /** Constructs whose target jnav does not compute: the cache entry is not shared at all. */
    static Stream<Map<String, String>> uncomputableReferences() {
        return Stream.of(
                Map.of("settings.gradle", "", "build.gradle", "def shared = new File(rootDir.parentFile, 'shared')\n"),
                Map.of("settings.gradle", "", "build.gradle", "def shared = projectDir.parent + '/shared'\n"),
                Map.of("pom.xml", POM.formatted("<properties><x>${user.dir}/x</x></properties>")),
                Map.of("pom.xml", POM.formatted("<properties><x>${project.parent.basedir}/x</x></properties>")),
                Map.of("pom.xml", POM.formatted("<profiles><profile><id>local</id><activation><file><exists>local.flag</exists>"
                        + "</file></activation></profile></profiles>")));
    }

    @Test
    void parentFileOfAnOrdinaryFileDoesNotTieTheKey() throws IOException {
        Map<String, String> files = Map.of("settings.gradle", "",
                "build.gradle", "tasks.register('x') { doLast { def f = file('build/x.txt'); f.parentFile.mkdirs() } }\n");
        assertEquals(key("p1/app", files), key("p2/app", files));
    }

    @ParameterizedTest
    @MethodSource("uncomputableReferences")
    void anUncomputableReferenceTiesTheKeyToTheBuild(Map<String, String> files) throws IOException {
        assertNotEquals(key("p/app", files), key("p/wt", files), files.toString());
    }

    @Test
    void aLinkInsideTheBuildTiesTheKeyToTheBuild() throws IOException {
        Path target = Files.createDirectories(dir.resolve("shared"));
        Map<String, String> files = Map.of("settings.gradle", "include 'lib'\n");
        BuildRoot a = build(dir.resolve("p/app"), files);
        BuildRoot b = build(dir.resolve("p/wt"), files);
        try {
            Files.createSymbolicLink(a.dir().resolve("lib"), target);
            Files.createSymbolicLink(b.dir().resolve("lib"), target);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "cannot create links here: " + e);
        }
        assertNotEquals(BuildInputs.key(a), BuildInputs.key(b));
    }

    @Test
    void anImplicitMavenParentIsTheParentDirectorysPom() throws IOException {
        Map<String, String> implicit = Map.of("pom.xml", POM.formatted(
                "<parent><groupId>g</groupId><artifactId>p</artifactId><version>1</version></parent>"));
        assertEquals(key("p/app", implicit), key("p/wt", implicit));
        // no pom.xml above: Maven takes the parent from the repository, as for every copy
        assertEquals(key("p1/app", implicit), key("p2/app", implicit));
        for (String parent : List.of("r1", "r2")) {
            Files.writeString(Files.createDirectories(dir.resolve(parent)).resolve("pom.xml"), "<project/>");
        }
        assertNotEquals(key("r1/app", implicit), key("r2/app", implicit));

        Map<String, String> none = Map.of("pom.xml", POM.formatted(
                "<parent><groupId>g</groupId><artifactId>p</artifactId><version>1</version><relativePath/></parent>"));
        assertEquals(key("q1/app", none), key("q2/app", none));
    }

    @Test
    void aWorktreeInsideTheBuildIsNotPartOfItsKey() throws IOException {
        Map<String, String> files = Map.of("pom.xml", POM.formatted(""));
        BuildRoot main = build(dir.resolve("main"), files);
        String before = BuildInputs.key(main);
        Path wt = Files.createDirectories(main.dir().resolve(".claude/worktrees/b"));
        Files.writeString(wt.resolve(".git"), "gitdir: " + main.dir().resolve(".git/worktrees/b") + "\n");
        Files.writeString(wt.resolve("pom.xml"), POM.formatted("<name>changed in the worktree</name>"));
        assertEquals(before, BuildInputs.key(main));
    }

    @Test
    void aLinkToAnOrdinaryFileOutsideDoesNotTieTheKey() throws IOException {
        Path target = Files.writeString(Files.createDirectories(dir.resolve("shared")).resolve("python"), "");
        Map<String, String> files = Map.of("settings.gradle", "");
        BuildRoot a = build(dir.resolve("p1/app"), files);
        BuildRoot b = build(dir.resolve("p2/app"), files);
        try {
            Files.createSymbolicLink(Files.createDirectories(a.dir().resolve("venv/bin")).resolve("python"), target);
            Files.createSymbolicLink(Files.createDirectories(b.dir().resolve("venv/bin")).resolve("python"), target);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "cannot create links here: " + e);
        }
        assertEquals(BuildInputs.key(a), BuildInputs.key(b));
    }

    @Test
    void mavenSettingsOfOneDirectoryAreNotSharedWithItsCopy() throws IOException {
        Map<String, String> files = Map.of("pom.xml", POM.formatted(""));
        BuildRoot a = build(dir.resolve("p/app"), files);
        BuildRoot b = build(dir.resolve("p/wt"), files);
        assertEquals(BuildInputs.key(a), BuildInputs.key(b));
        MavenConfig.update(a.dir(), new MavenConfig.Entry(null, null, null, null, null, List.of("-Pcorp"), null));
        assertNotEquals(BuildInputs.key(a), BuildInputs.key(b));
    }

    @Test
    void localPropertiesArePartOfTheKey() throws IOException {
        Map<String, String> files = new LinkedHashMap<>(Map.of("settings.gradle", "", "local.properties", "sdk.dir=/a\n"));
        String a = key("p1/app", files);
        files.put("local.properties", "sdk.dir=/b\n");
        assertNotEquals(a, key("p2/app", files));
    }

    @Test
    void gradlePropertiesOfGradleUserHomeArePartOfTheKey() throws IOException {
        BuildRoot root = build(dir.resolve("app"), Map.of("settings.gradle", ""));
        Path home = Files.createDirectories(dir.resolve("gradle-home"));
        String before = BuildInputs.key(root, home);
        Files.writeString(home.resolve("gradle.properties"), "corpRepo=https://repo.example\n");
        assertNotEquals(before, BuildInputs.key(root, home));
    }

    private static void jar(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "jar " + file);
    }

    /** {@code fileTree("libs")} takes a new jar without a change of any build file. */
    @ParameterizedTest
    @ValueSource(strings = {"implementation fileTree('libs')", "implementation files(file('libs').listFiles())",
            "implementation files('libs').asFileTree", "implementation files(file('libs').list())",
            "repositories { flatDir { dirs 'libs' } }"})
    void aNewJarChangesTheKeyOfABuildThatTakesWholeDirectories(String script) throws IOException {
        BuildRoot root = build(dir.resolve("app"), Map.of("settings.gradle", "", "sub/build.gradle", script));
        String before = BuildInputs.key(root);
        jar(root.dir().resolve("sub/libs/one.jar"));
        String one = BuildInputs.key(root);
        assertNotEquals(before, one);

        Files.writeString(root.dir().resolve("sub/libs/one.jar"), "rebuilt");
        jar(root.dir().resolve("sub/build/libs/sub.jar"));
        jar(root.dir().resolve("gradle/wrapper/gradle-wrapper.jar"));
        Files.writeString(root.dir().resolve("sub/libs/readme.txt"), "");
        jar(root.dir().resolve("sub/src/test/resources/fixture.jar"));
        assertEquals(one, BuildInputs.key(root));

        jar(root.dir().resolve("sub/src/main/webapp/WEB-INF/lib/two.jar"));
        assertNotEquals(one, BuildInputs.key(root));
    }

    @Test
    void copiesWithTheSameJarsShareTheKey() throws IOException {
        Map<String, String> files = Map.of("settings.gradle", "", "build.gradle", "dependencies { implementation fileTree('libs') }");
        BuildRoot a = build(dir.resolve("p1/app"), files);
        BuildRoot b = build(dir.resolve("p2/app"), files);
        jar(a.dir().resolve("libs/one.jar"));
        assertNotEquals(BuildInputs.key(a), BuildInputs.key(b));
        jar(b.dir().resolve("libs/one.jar"));
        assertEquals(BuildInputs.key(a), BuildInputs.key(b));
    }

    /** A downloaded jar in one checkout must not cost the others the shared list. */
    @Test
    void jarsDoNotMatterToABuildThatNamesThemOneByOne() throws IOException {
        for (Map<String, String> files : List.of(
                Map.of("settings.gradle", "", "build.gradle", "dependencies { implementation files('libs/one.jar') }"),
                Map.of("pom.xml", POM.formatted("<!-- fileTree -->")))) {
            BuildRoot root = build(Files.createTempDirectory(dir, "app"), files);
            String before = BuildInputs.key(root);
            jar(root.dir().resolve("run/mods/x.jar"));
            assertEquals(before, BuildInputs.key(root));
        }
    }
}
