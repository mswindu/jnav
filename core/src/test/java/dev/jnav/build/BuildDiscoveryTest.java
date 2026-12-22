package dev.jnav.build;

import dev.jnav.TestBuilds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BuildDiscoveryTest {
    @TempDir
    Path home;

    @Test
    void sampleSkipsTheSystemFoldersOfAHomeDirectory() throws IOException {
        TestBuilds.settingsGradle(home.resolve("AppData").resolve("cached"), "");
        TestBuilds.settingsGradle(home.resolve("Library").resolve("cached"), "");
        Path mine = TestBuilds.settingsGradle(home.resolve("code").resolve("mine"), "").getParent();

        // more builds allowed than there are: only the skipped folders may be missing
        List<Path> found = BuildDiscovery.sample(home, 10, Duration.ofMinutes(1)).stream().map(BuildRoot::dir).toList();

        assertEquals(List.of(mine), found);
    }

    // ---- a directory inside a build ----

    private Path file(String path, String content) throws IOException {
        Path f = home.resolve(path);
        Files.createDirectories(f.getParent());
        return Files.writeString(f, content);
    }

    private List<String> builds(String start) {
        return BuildDiscovery.discover(home.resolve(start)).stream()
                .map(b -> b.kind() + " " + home.relativize(b.dir()).toString().replace('\\', '/')).toList();
    }

    /** {@code core/network} with nothing in {@code core}, as in many Android projects: a build of its own could not run. */
    @Test
    void aGradleModuleBelowAFolderWithoutABuildFileBelongsToTheBuildAbove() throws IOException {
        file("app/settings.gradle.kts", "include(\":core:network\", \":core:data\")\n"
                + "include(\":text\")\nproject(\":text\").projectDir = file(\"$rootDir/tools/x/text\")");
        file("app/core/network/build.gradle.kts", "");
        file("app/core/network/src/main/kotlin/A.kt", "");
        file("app/core/data/build.gradle.kts", "");
        file("app/tools/x/text/build.gradle", "");

        for (String start : List.of("app", "app/core/network", "app/core/network/src/main", "app/core", "app/tools/x/text")) {
            assertEquals(List.of("GRADLE app"), builds(start), start);
        }
        assertEquals(new BuildRoot(home.resolve("app"), BuildRoot.Kind.GRADLE), BuildDiscovery.enclosing(home.resolve("app/core/network")));
    }

    @Test
    void aGradleBuildThatTheOneAboveDoesNotNameIsNotAModule() throws IOException {
        file("settings.gradle", "include 'app:samples:two'"); // one further up does not count
        file("app/settings.gradle", "include 'samples', 'two', 'other:samples:two', 'samples:two-b'");
        file("app/samples/one/settings.gradle", "");
        file("app/samples/two/build.gradle", "");
        assertEquals(List.of("GRADLE app/samples/one"), builds("app/samples/one"));
        assertEquals(List.of("GRADLE app/samples/two"), builds("app/samples/two"));
        assertEquals(List.of("GRADLE app/samples/one", "GRADLE app/samples/two"), builds("app/samples"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"include 'core:network'", "include 'core/network'", "include ':x',\n  ':core:network' // the network",
            "maven { url 'https://repo.example.org' }\ninclude(':core:network')", "exclude '**/*.x'\ninclude ':core:network'\nexclude '**/*.y'",
            "include ':net'\nproject(':net').projectDir = new File(rootDir, 'core/network')"})
    void theModuleIsNamedInTheSettings(String settings) throws IOException {
        file("app/settings.gradle", settings);
        file("app/core/network/build.gradle", "");
        assertEquals(List.of("GRADLE app"), builds("app/core/network"));
    }

    /** Its dependencies are not in the list of the build above: "not found" there would say nothing about it. */
    @ParameterizedTest
    @ValueSource(strings = {"includeBuild 'core/network'", "pluginManagement { includeBuild(\"core/network\") }",
            "// include ':core:network'", "include ':x' // ':core:network' is gone", "/* include ':x'\n include ':core:network' */"})
    void aBuildThatIsOnlyIncludedOrCommentedOutIsNotAModule(String settings) throws IOException {
        file("app/settings.gradle", settings);
        file("app/core/network/build.gradle", "");
        assertEquals(List.of("GRADLE app/core/network"), builds("app/core/network"));
    }

    /** Gradle started there takes the settings that lie there. */
    @Test
    void aFolderWithSettingsOfItsOwnIsABuildOfItsOwn() throws IOException {
        file("app/settings.gradle", "include ':core:network'");
        file("app/core/network/settings.gradle", "");
        assertEquals(List.of("GRADLE app/core/network"), builds("app/core/network"));
    }

    @Test
    void theBuildAboveMayBeAModuleItself() throws IOException {
        file("app/pom.xml", "<project><modules><module>x/mid</module></modules></project>");
        file("app/x/mid/pom.xml", "<project><modules><module>y/leaf</module><!-- <module>y/old</module> --></modules></project>");
        file("app/x/mid/y/leaf/pom.xml", "<project/>");
        file("app/x/mid/y/old/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app"), builds("app/x/mid/y/leaf"));
        assertEquals(List.of("MAVEN app/x/mid/y/old"), builds("app/x/mid/y/old"));
    }

    /** The profile is off in jnav's run, so the list of the build above says nothing about the module. */
    @Test
    void aMavenModuleOfAProfileIsABuildOfItsOwn() throws IOException {
        file("app/pom.xml", "<project><modules><module>it/two</module></modules><profiles><profile><id>it</id>"
                + "<modules><module>it/one</module></modules></profile></profiles></project>");
        file("app/it/one/pom.xml", "<project/>");
        file("app/it/two/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app/it/one"), builds("app/it/one"));
        assertEquals(List.of("MAVEN app"), builds("app/it/two"));
    }

    @Test
    void aMavenModuleBelowAFolderWithoutAPomBelongsToThePomThatListsIt() throws IOException {
        file("app/pom.xml", "<project><modules><module>core/api</module>\n<module> core\\impl/pom.xml </module></modules></project>");
        file("app/core/api/pom.xml", "<project/>");
        file("app/core/impl/pom.xml", "<project/>");
        file("app/samples/one/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app"), builds("app/core/api"));
        assertEquals(List.of("MAVEN app"), builds("app/core"));
        assertEquals(List.of("MAVEN app/samples/one"), builds("app/samples/one"));
    }

    /** Not valid UTF-8, and with modules that are no paths. */
    @Test
    void anOldPomAboveIsReadAllTheSame() throws IOException {
        Files.write(file("app/pom.xml", ""), "<project><name>Z\u00fcrich</name><modules><module>${x}*?</module><module>a/b</module></modules></project>"
                .getBytes(StandardCharsets.ISO_8859_1));
        file("app/a/b/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app"), builds("app/a/b"));
    }

    @Test
    void repositoriesInAFolderStayApart() throws IOException {
        file("code/a/settings.gradle", "");
        file("code/b/build.gradle", "");
        file("code/c/pom.xml", "<project/>");
        assertEquals(List.of("GRADLE code/a", "GRADLE code/b", "MAVEN code/c"), builds("code"));
        assertEquals(List.of("GRADLE code/b"), builds("code/b"));
    }
}
