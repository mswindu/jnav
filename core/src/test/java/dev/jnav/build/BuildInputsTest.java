package dev.jnav.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * Which files are part of the cache key. One that is missing there keeps an outdated jar list alive: jnav then says for sure
 * that a class is not on the classpath, although the dependency was just added. One too many runs Gradle or Maven for nothing.
 */
class BuildInputsTest {
    @TempDir
    Path dir;

    /** Writes the files (path → content) of a build in {@code dir/where/app}; Maven if there is a pom.xml at the root. */
    private BuildRoot build(String where, Map<String, String> files) throws IOException {
        Path root = Files.createDirectories(dir.resolve(where).resolve("app"));
        for (Map.Entry<String, String> e : files.entrySet()) {
            Path f = root.resolve(e.getKey()).normalize();
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
        }
        return new BuildRoot(root, files.containsKey("pom.xml") ? BuildRoot.Kind.MAVEN : BuildRoot.Kind.GRADLE);
    }

    private static void change(BuildRoot root, String file) throws IOException {
        Path f = root.dir().resolve(file).normalize();
        Files.createDirectories(f.getParent());
        Files.writeString(f, (Files.exists(f) ? Files.readString(f) : "") + "\nchanged");
    }

    private static String pom(String artifact, String content) {
        return "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>" + artifact
                + "</artifactId><version>1</version><packaging>pom</packaging>" + content + "</project>";
    }

    /** The files of a build and the one of them that changes. */
    static Stream<Arguments> inputs() {
        String gradle = "rootProject.name = 'app'\n";
        return Stream.of(
                // convention plugins of an included build, wherever it lies
                arguments("gradle/plugins/src/main/kotlin/java-conv.gradle.kts", Map.of("settings.gradle.kts", "includeBuild(\"gradle/plugins\")",
                        "gradle/plugins/settings.gradle.kts", "", "gradle/plugins/build.gradle.kts", "plugins { `kotlin-dsl` }")),
                arguments("build-conventions/src/main/groovy/conv.gradle", Map.of("settings.gradle", gradle + "includeBuild 'build-conventions'",
                        "build-conventions/settings.gradle", "", "build-conventions/build.gradle", "plugins { id 'groovy-gradle-plugin' }")),
                arguments("conventions/jvm/src/main/java/conv/JvmPlugin.java", Map.of("settings.gradle", gradle,
                        "conventions/settings.gradle", "include 'jvm'", "conventions/jvm/build.gradle", "plugins { id 'java-gradle-plugin' }")),
                arguments("plug/src/main/kotlin/Conv.kt", Map.of("settings.gradle.kts", "pluginManagement { includeBuild(\"plug\") }",
                        "plug/build.gradle.kts", "dependencies { compileOnly(gradleApi()) }")),
                arguments("buildSrc/src/main/kotlin/Versions.kt", Map.of("settings.gradle", gradle)),
                // versions kept in a file of data
                arguments("versions.properties", Map.of("settings.gradle.kts", "plugins { id(\"de.fayard.refreshVersions\") version \"0.60.5\" }")),
                arguments("gradle/deps.json", Map.of("settings.gradle", gradle)),
                arguments("gradle/verification-metadata.xml", Map.of("settings.gradle", gradle)),
                arguments("deps.json", Map.of("settings.gradle", gradle, "deps.json", "{}",
                        "build.gradle", "def deps = new groovy.json.JsonSlurper().parse(file('deps.json'))")),
                arguments("lib/deps.properties", Map.of("settings.gradle", gradle, "lib/deps.properties", "",
                        "lib/build.gradle.kts", "val p = java.util.Properties().apply { load(file(\"deps.properties\").inputStream()) }")),
                arguments("config/versions.yaml", Map.of("settings.gradle", gradle, "config/versions.yaml", "",
                        "lib/build.gradle", "def v = new groovy.yaml.YamlSlurper().parse(new File(\"$rootDir/config/versions.yaml\"))")),
                arguments("config/versions.toml", Map.of("settings.gradle", gradle, "config/versions.toml", "",
                        "lib/build.gradle", "def v = new File(\"${rootProject.projectDir}/config/versions.toml\").text")),
                arguments("config/versions.json", Map.of("settings.gradle", gradle + "includeBuild 'plug'", "config/versions.json", "",
                        "plug/build.gradle", "plugins { id 'groovy-gradle-plugin' }",
                        "plug/src/main/groovy/conv.gradle", "def v = file(\"$rootDir/config/versions.json\").text")),
                // a module in a folder named like the output of a build
                arguments("tools/build/versions.json", Map.of("settings.gradle", gradle, "tools/build/versions.json", "",
                        "tools/build/build.gradle", "def v = file('versions.json').text")),
                arguments("tools/build/build.gradle", Map.of("settings.gradle", gradle + "include 'tools:build'", "tools/build/build.gradle", "")),
                arguments("build/pom.xml", Map.of("pom.xml", pom("app", "<modules><module>build</module></modules>"), "build/pom.xml", pom("build", ""))),
                // a module in a folder of sources
                arguments("src/tool/pom.xml", Map.of("pom.xml", pom("app", "<modules><module>src/tool</module></modules>"), "src/tool/pom.xml", pom("tool", ""))),
                // POMs with a name of their own
                arguments("core/pom-cloud.xml", Map.of("pom.xml", pom("app", "<modules><module>core/pom-cloud.xml</module></modules>"),
                        "core/pom-cloud.xml", pom("core", ""))),
                arguments("parent-pom.xml", Map.of("pom.xml", pom("app", "<modules><module>core</module></modules>"), "parent-pom.xml", pom("parent", ""),
                        "core/pom.xml", "<project><parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version>"
                                + "<relativePath>../parent-pom.xml</relativePath></parent><artifactId>core</artifactId></project>")),
                arguments("core/api/api.xml", Map.of("pom.xml", pom("app", "<modules><module>core/all.xml</module></modules>"),
                        "core/all.xml", pom("core", "<modules>\n<module> api/api.xml </module>\n</modules>"), "core/api/api.xml", pom("api", ""))));
    }

    @ParameterizedTest
    @MethodSource("inputs")
    void aFileThatCanChangeTheListIsPartOfTheKey(String changed, Map<String, String> files) throws IOException {
        BuildRoot root = build("p1", files);
        BuildRoot copy = build("p2", files);
        assertEquals(BuildInputs.key(copy), BuildInputs.key(root)); // and from now on both are known, see KeyAfterEditsTest
        change(root, changed);
        assertNotEquals(BuildInputs.key(copy), BuildInputs.key(root));
        change(copy, changed);
        assertEquals(BuildInputs.key(copy), BuildInputs.key(root), "a copy with the same files shares the list");
    }

    /** What the build files name outside the build. */
    static Stream<Arguments> outsideInputs() {
        return Stream.of(
                arguments("../common.gradle", Map.of("settings.gradle", "", "build.gradle", "apply from: '../common.gradle'", "../common.gradle", "")),
                arguments("../lib/build.gradle.kts", Map.of("settings.gradle", "includeBuild('../lib')", "../lib/build.gradle.kts", "")),
                arguments("../lib/settings.gradle", Map.of("settings.gradle", "includeBuild('../lib')", "../lib/settings.gradle", "")),
                arguments("../lib/gradle.properties", Map.of("settings.gradle", "includeBuild('../lib')", "../lib/gradle.properties", "")),
                arguments("../lib/api.xml", Map.of("pom.xml", pom("app", "<modules><module>core/all.xml</module></modules>"),
                        "core/all.xml", pom("core", "<modules><module>../../lib/api.xml</module></modules>"), "../lib/api.xml", pom("api", ""))),
                arguments("../lib/gradle/libs.versions.toml", Map.of("settings.gradle", "includeBuild('../lib')", "../lib/gradle/libs.versions.toml", "")),
                arguments("../parent/pom.xml", Map.of("pom.xml", "<project><parent><groupId>g</groupId><artifactId>p</artifactId><version>1</version>"
                        + "<relativePath>../parent/pom.xml</relativePath></parent><artifactId>app</artifactId></project>", "../parent/pom.xml", pom("p", ""))),
                // a parent of the parent, found where Maven looks for one that names no path
                arguments("../../pom.xml", Map.of("pom.xml", CHILD.formatted("mid", "app"), "../pom.xml", CHILD.formatted("top", "mid"),
                        "../../pom.xml", pom("top", ""))),
                arguments("../gradle/wrapper/gradle-wrapper.properties", Map.of("settings.gradle", "", "../gradle/wrapper/gradle-wrapper.properties", "")),
                arguments("../core/pom.xml", Map.of("pom.xml", pom("app", "<modules><module>../core</module></modules>"), "../core/pom.xml", pom("core", ""))));
    }

    private static final String CHILD = "<project><parent><groupId>g</groupId><artifactId>%s</artifactId><version>1</version></parent>"
            + "<artifactId>%s</artifactId></project>";

    @ParameterizedTest
    @MethodSource("outsideInputs")
    void aBuildFileOutsideTheBuildIsPartOfTheKey(String changed, Map<String, String> files) throws IOException {
        BuildRoot root = build("p", files);
        String before = BuildInputs.key(root);
        change(root, changed);
        assertNotEquals(before, BuildInputs.key(root));
    }

    private static final String COUNTS_UP = "def f = file('version.properties')\ndef p = new Properties()\nf.withInputStream { p.load(it) }\n"
            + "p.CODE = (p.CODE.toInteger() + 1).toString()\np.store(f.newWriter(), null)\n";

    /** Files that change all the time without a change of the dependencies: each would run the build tool. */
    static Stream<Arguments> others() {
        String gradle = "rootProject.name = 'app'\n";
        String large = "x".repeat(1 << 20) + "x";
        return Stream.of(
                arguments("src/main/java/A.java", Map.of("settings.gradle", gradle, "build.gradle", "plugins { id 'java' }")),
                arguments("sample/src/main/java/A.java", Map.of("settings.gradle", gradle, "sample/settings.gradle", "",
                        "sample/build.gradle", "plugins { id 'java' }\nbuildscript { dependencies { classpath 'org.x:x-gradle-plugin:1' } }")),
                // the build of a Gradle plugin cannot apply that plugin to itself
                arguments("plugin/src/main/kotlin/P.kt", Map.of("settings.gradle", gradle + "include 'plugin'",
                        "plugin/build.gradle.kts", "plugins { `kotlin-dsl` }")),
                arguments("plugin/src/main/kotlin/P.kt", Map.of("settings.gradle", gradle + "include 'plugin'", "sample/settings.gradle", "",
                        "plugin/build.gradle.kts", "plugins { `java-gradle-plugin` }")),
                // nor can its sample, which includes it
                arguments("src/main/kotlin/P.kt", Map.of("settings.gradle", gradle, "build.gradle.kts", "plugins { `java-gradle-plugin` }",
                        "sample/settings.gradle", "includeBuild('..')")),
                arguments("large.json", Map.of("settings.gradle", gradle, "large.json", large, "build.gradle", "def x = file('large.json').text")),
                arguments("../large.xml", Map.of("pom.xml", pom("app", "<file>../large.xml</file>"), "../large.xml", large)),
                // jnav's own run of Gradle would change these, and so start the next one
                arguments("version.properties", Map.of("settings.gradle", gradle, "version.properties", "CODE=1", "build.gradle", COUNTS_UP)),
                arguments("gradle/version.properties", Map.of("settings.gradle", gradle, "gradle/version.properties", "CODE=1",
                        "build.gradle", COUNTS_UP.replace("version.properties", "gradle/version.properties"),
                        "app/build.gradle", "def v = new File(\"$rootDir/gradle/version.properties\").text")),
                arguments("../version.properties", Map.of("settings.gradle", gradle, "../version.properties", "CODE=1",
                        "build.gradle", COUNTS_UP.replace("version.properties", "../version.properties"))),
                arguments("stamp.json", Map.of("settings.gradle", gradle, "stamp.json", "", "build.gradle", "file('stamp.json').text = \"${new Date()}\"")),
                // a script that reads something else
                arguments("src/main/openapi/shop.yaml", Map.of("settings.gradle", gradle, "src/main/openapi/shop.yaml", "", "build.gradle",
                        "keystore.load(file('k.jks').newInputStream())\nopenApiGenerate { inputSpec = \"$projectDir/src/main/openapi/shop.yaml\" }")),
                arguments("build/deps.json", Map.of("settings.gradle", gradle, "build/deps.json", "",
                        "build.gradle", "def d = new groovy.json.JsonSlurper().parse(file('build/deps.json'))")),
                // only passed on to a linter or a generator, as in most projects
                arguments("config/detekt.yml", Map.of("settings.gradle", gradle, "config/detekt.yml", "",
                        "build.gradle.kts", "detekt { config.setFrom(\"config/detekt.yml\") }")),
                arguments("gradle/spotbugs-exclude.xml", Map.of("settings.gradle", gradle, "build.gradle", "def x = file('gradle/spotbugs-exclude.xml').text")),
                arguments("../lib/x.jar", Map.of("settings.gradle", gradle, "../lib/x.jar", "", "build.gradle", "dependencies { implementation files('../lib/x.jar') }")),
                arguments("build-logic/.kotlin/sessions/x.salive", Map.of("settings.gradle", gradle, "build-logic/settings.gradle", "")),
                arguments("config/app.json", Map.of("settings.gradle", gradle, "config/app.json", "")),
                arguments("README.md", Map.of("settings.gradle", gradle, "README.md", "", "build.gradle", "def f = file('README.md')")),
                arguments("gradle/wrapper/gradle-wrapper.jar", Map.of("settings.gradle", gradle)),
                arguments("gradle/plugins/build/classes/x.txt", Map.of("settings.gradle", gradle, "gradle/plugins/build.gradle.kts", "")),
                arguments("core/pom-old.xml", Map.of("pom.xml", pom("app", "<modules><module>core</module></modules>"), "core/pom.xml", pom("core", ""))),
                arguments("core/src/main/resources/a.xml", Map.of("pom.xml", pom("app", ""), "core/pom.xml", pom("core", ""))),
                arguments("target/classes/a.xml", Map.of("pom.xml", pom("app", ""))));
    }

    @ParameterizedTest
    @MethodSource("others")
    void aFileThatCannotChangeTheListIsNotPartOfTheKey(String changed, Map<String, String> files) throws IOException {
        BuildRoot root = build("p", files);
        String before = BuildInputs.key(root);
        change(root, changed);
        assertEquals(before, BuildInputs.key(root));
    }

    /** Dots in prose are no path to a place outside the build, which only copies in the same folder would share. */
    @Test
    void textInTheBuildLogicDoesNotTieTheKeyToAPlace() throws IOException {
        Map<String, String> files = Map.of("settings.gradle", "", "build-logic/README.md", "Add versions, plugins and so on ...",
                "gradle/licenses.json", "{ \"text\": \"see .. for more\" }");
        assertEquals(BuildInputs.key(build("p1", files)), BuildInputs.key(build("p2", files)));
    }

    /** Its own folder is where the paths in a POM begin, whatever its name. */
    @Test
    void aPomWithANameOfItsOwnDoesNotTieTheKeyToAPlace() throws IOException {
        Map<String, String> files = Map.of("pom.xml", pom("app", "<modules><module>core/pom-cloud.xml</module></modules>"),
                "core/pom-cloud.xml", "<project><parent><groupId>g</groupId><artifactId>app</artifactId><version>1</version>"
                        + "<relativePath>../pom.xml</relativePath></parent><artifactId>core</artifactId></project>");
        assertEquals(BuildInputs.key(build("p1", files)), BuildInputs.key(build("p2", files)));
    }

    /** Some file systems list a folder in the order in which its files were made. */
    @Test
    void theOrderInWhichFilesAreListedDoesNotMatter() throws IOException {
        List<String> files = List.of("settings.gradle", "plug/settings.gradle", "plug/a/build.gradle", "plug/a/src/main/java/A.java",
                "plug/b/build.gradle", "plug/b/src/main/java/B.java");
        assertEquals(keyInZip("one.zip", files), keyInZip("two.zip", files.reversed()));
    }

    private String keyInZip(String zip, List<String> files) throws IOException {
        try (FileSystem fs = FileSystems.newFileSystem(dir.resolve(zip), Map.of("create", "true"))) {
            for (String f : files) {
                Path p = fs.getPath("/app", f);
                Files.createDirectories(p.getParent());
                Files.writeString(p, f.endsWith("build.gradle") ? "plugins { id 'java-gradle-plugin' }" : "");
            }
            return BuildInputs.key(new BuildRoot(fs.getPath("/app"), BuildRoot.Kind.GRADLE));
        }
    }

    /** On Windows {@code q:} there is another drive, which need not exist. */
    @Test
    void anOddPathOutsideIsNoError() throws IOException {
        BuildInputs.key(build("p", Map.of("settings.gradle", "", "build.gradle", "apply from: '../q:/x.gradle'")));
    }

    /** A POM that lists itself, or two that list each other, must not be read for ever. */
    @Test
    void pomsThatNameEachOtherAreReadOnce() throws IOException {
        BuildRoot root = build("p", Map.of("pom.xml", pom("app", "<modules><module>a.xml</module></modules>"),
                "a.xml", pom("a", "<modules><module>b.xml</module><module>a.xml</module></modules>"),
                "b.xml", pom("b", "<modules><module>a.xml</module></modules>")));
        String before = BuildInputs.key(root);
        for (String f : List.of("a.xml", "b.xml")) {
            change(root, f);
            String after = BuildInputs.key(root);
            assertNotEquals(before, after, f);
            before = after;
        }
    }
}
