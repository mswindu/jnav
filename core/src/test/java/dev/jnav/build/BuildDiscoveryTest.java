package dev.jnav.build;

import dev.jnav.TestBuilds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /** A leftover, or for opening the module alone: the build that names it has its dependencies for sure. */
    @Test
    void aModuleWithSettingsOfItsOwnBelongsToTheBuildThatNamesIt() throws IOException {
        file("app/settings.gradle", "include ':core:network'");
        file("app/core/network/settings.gradle", "");
        file("app/core/other/settings.gradle", "");
        assertEquals(List.of("GRADLE app"), builds("app/core/network"));
        assertEquals(List.of("GRADLE app/core/other"), builds("app/core/other"));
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

    /** Before the first run nobody knows whether the profile is on. The list says it, until a build file changes. */
    @Test
    void theListOfTheBuildAboveDecidesWhetherItHasAModule() throws IOException {
        file("app/pom.xml", "<project><modules><module>it/two</module></modules><profiles><profile><id>it</id>"
                + "<modules><module>it/one</module></modules></profile></profiles></project>");
        file("app/it/one/pom.xml", "<project/>");
        file("app/it/two/pom.xml", "<project/>");
        for (String module : List.of("it/one", "it/two")) assertEquals(List.of("MAVEN app"), builds("app/" + module), module);
        TestBuilds.buildOf(home.resolve("app"), List.of("", "it/two"), List.of());
        assertEquals(List.of("MAVEN app/it/one"), builds("app/it/one"));
        assertEquals(List.of("MAVEN app"), builds("app/it/two"));
        file("app/pom.xml", "<project><modules><module>it/one</module><module>it/two</module></modules></project>");
        assertEquals(List.of("MAVEN app"), builds("app/it/one"), "the list is outdated");
    }

    /** Named by a script that includes builds in its own way, or as the name of the project. */
    @Test
    void aBuildThatOnlyLooksLikeAModuleIsABuildOfItsOwnOnceTheListIsThere() throws IOException {
        file("app/settings.gradle", "rootProject.name = 'server'\nlistOf(\"logic\").forEach { includeBuild(it) }\n");
        file("app/logic/settings.gradle", "include 'plugin'");
        file("app/logic/plugin/build.gradle", "");
        file("app/server/pom.xml", "<project/>");
        file("app/old/build.gradle", "");
        TestBuilds.buildOf(home.resolve("app"), List.of(""), List.of("logic"));
        assertEquals(List.of("GRADLE app/logic"), builds("app/logic"));
        assertEquals(List.of("GRADLE app/logic"), builds("app/logic/plugin"));
        assertEquals(List.of("MAVEN app/server"), builds("app/server"));
        assertEquals(List.of("GRADLE app"), builds("app/old"), "Gradle cannot be started there");
    }

    /** As Kafka's {@code streams}: the script at the top configures the module, and a sample in its folder is another build. */
    @Test
    void aModuleWithoutABuildFileIsNotMistakenForTheSamplesInIt() throws IOException {
        file("app/settings.gradle", "include 'streams'\ninclude 'tools:cli'\n// " + home);
        file("app/streams/quickstart/pom.xml", "<project/>");
        file("app/streams/src/main/java/A.java", "");
        assertEquals(List.of("GRADLE app"), builds("app/streams"));
        file("app/tools/sample/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app/tools/sample"), builds("app/tools"), "a folder of modules is none");
        file("app/named/by/code/sample/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app/named/by/code/sample"), builds("app/named/by/code"));
        TestBuilds.buildOfModules(home.resolve("app"), List.of(new ResolvedBuild.Module("", null, false),
                new ResolvedBuild.Module("tools", null, true), new ResolvedBuild.Module("named/by/code", 17, false)), List.of());
        assertEquals(List.of("GRADLE app"), builds("app/named/by/code"), "the list knows it");
        assertEquals(List.of("MAVEN app/tools/sample"), builds("app/tools"), "it has no code");
        assertEquals(List.of("MAVEN app/streams/quickstart"), builds("app/streams"), "the list, which is up to date, does not have it");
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

    /** Directly below the build, without a folder between: the build tool started there would take the build that lies there. */
    @Test
    void aBuildOfItsOwnInsideAnotherIsFoundFromItsFolder() throws IOException {
        file("app/pom.xml", "<project><modules><module>core</module></modules></project>");
        file("app/core/pom.xml", "<project/>");
        file("app/tool/build.gradle", "");
        file("app/plugins/settings.gradle", "include 'one'");
        file("app/plugins/one/build.gradle", "");
        file("app/sample/pom.xml", "<project><modules><module>one</module></modules></project>");
        file("app/sample/one/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app"), builds("app"));
        assertEquals(List.of("MAVEN app"), builds("app/core"));
        assertEquals(List.of("GRADLE app/tool"), builds("app/tool"));
        assertEquals(List.of("GRADLE app/plugins"), builds("app/plugins/one"));
        assertEquals(List.of("MAVEN app/sample"), builds("app/sample/one"));
    }

    @Test
    void aGradleBuildWithSettingsOfItsOwnInsideAnotherIsFoundFromItsFolder() throws IOException {
        file("app/settings.gradle", "include 'core'\nincludeBuild('plug')\npluginManagement { includeBuild 'logic' }");
        for (String module : List.of("core", "plug", "logic", "buildSrc", "sample")) {
            file("app/" + module + "/build.gradle", "");
            if (!module.equals("core")) file("app/" + module + "/settings.gradle", "");
        }
        file("app/logic/convention/build.gradle", "");
        file("app/mvn/pom.xml", "<project/>");
        file("other/build.gradle", "");
        file("other/buildSrc/build.gradle", "");
        assertEquals(List.of("GRADLE app"), builds("app/core"));
        for (String own : List.of("plug", "logic", "buildSrc", "sample")) assertEquals(List.of("GRADLE app/" + own), builds("app/" + own), own);
        assertEquals(List.of("GRADLE app/logic"), builds("app/logic/convention"));
        assertEquals(List.of("GRADLE other/buildSrc"), builds("other/buildSrc"));
        assertEquals(List.of("MAVEN app/mvn"), builds("app/mvn"));
    }

    /** A module without settings and without a mention may be included by code, as {@code rootDir.listFiles()...}. */
    @Test
    void aGradleModuleThatTheSettingsDoNotNameStaysAModule() throws IOException {
        file("app/settings.gradle", "file('.').eachDir { include it.name }");
        file("app/core/build.gradle", "");
        assertEquals(List.of("GRADLE app"), builds("app/core"));
    }

    @Test
    void modulesOfAMavenBuildAreRecognizedHoweverTheyAreListed() throws IOException {
        file("app/pom.xml", "<project><modules><module>group/a</module><module>./b</module><module>it/pom-8.xml</module></modules>"
                + "<profiles><profile><modules><module>off</module></modules></profile></profiles></project>");
        file("app/group/pom.xml", "<project/>");
        file("app/group/a/pom.xml", "<project/>");
        file("app/b/pom.xml", "<project/>");
        file("app/it/pom.xml", "<project/>");
        for (String module : List.of("group/a", "b", "it")) assertEquals(List.of("MAVEN app"), builds("app/" + module), module);
        assertEquals(List.of("MAVEN app/group"), builds("app/group"));
        assertEquals(List.of("", "group/a", "b", "it"), BuildDiscovery.modules(home.resolve("app")));
    }

    /** The usual parent beside the modules, and Maven 4, which takes the folders if the POM names none. */
    @Test
    void aMavenModuleMayBeNamedByAnotherModuleOrByNobody() throws IOException {
        file("app/pom.xml", "<project><modules><module>parent</module></modules></project>");
        file("app/parent/pom.xml", "<project><modules><module>../core</module><module>../parent</module></modules></project>");
        file("app/core/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app"), builds("app/core"));
        assertEquals(List.of("", "parent", "core"), BuildDiscovery.modules(home.resolve("app")));

        file("four/pom.xml", "<project xmlns=\"http://maven.apache.org/POM/4.1.0\"><packaging>pom</packaging></project>");
        file("four/core/pom.xml", "<project/>");
        file("four/docs/readme.txt", "");
        assertEquals(List.of("MAVEN four"), builds("four/core"));
        assertEquals(List.of("", "core"), BuildDiscovery.modules(home.resolve("four")));
    }

    /** No path leads there from the root. Elsewhere {@code D:} is the name of a folder. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void aMavenModuleOnAnotherDriveOrComputerIsLeftOut() throws IOException {
        file("app/pom.xml", "<project><modules><module>Q:/other</module><module>//host/share/m</module><module>core</module></modules></project>");
        file("app/core/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app"), builds("app/core"));
        assertEquals(List.of("", "core"), BuildDiscovery.modules(home.resolve("app")));
    }

    /** Added by code, by a profile that is on, by another module: the text above does not say so, but the last run had them. */
    @Test
    void aModuleOfTheLastRunBelongsToItsBuild() throws IOException {
        file("app/pom.xml", "<project/>");
        file("app/it/pom.xml", "<project/>");
        file("app/deep/down/pom.xml", "<project/>");
        file("app/sample/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app/it"), builds("app/it"));
        TestBuilds.buildOf(home.resolve("app"), List.of("", "it", "deep/down"), List.of());
        for (String module : List.of("it", "deep/down")) assertEquals(List.of("MAVEN app"), builds("app/" + module), module);
        assertEquals(List.of("MAVEN app/sample"), builds("app/sample"));
    }

    @Test
    void aBuildToolRunsInABuildOfItsOwnOnly() throws IOException {
        file("app/settings.gradle", "");
        file("app/old/build.gradle", ""); // "not part of the build defined by settings file"
        file("app/buildSrc/build.gradle", "");
        file("app/lib/settings.gradle", "");
        file("app/sample/pom.xml", "<project/>");
        file("other/tool/build.gradle", "");
        assertFalse(BuildDiscovery.runsAlone(home.resolve("app/old")));
        for (String own : List.of("app/buildSrc", "app/lib", "app/sample", "other/tool")) assertTrue(BuildDiscovery.runsAlone(home.resolve(own)), own);
    }

    /** Maven 4 calls the modules subprojects. */
    @Test
    void subprojectsAreModules() throws IOException {
        file("app/pom.xml", "<project><subprojects><subproject>core</subproject></subprojects></project>");
        file("app/core/pom.xml", "<project/>");
        assertEquals(List.of("MAVEN app"), builds("app/core"));
    }

    /** Both tools in every folder. A module that only Maven has is not in the list, which comes from Gradle. */
    @Test
    void aProjectWithBothToolsIsOneBuild() throws IOException {
        file("app/pom.xml", "<project><modules><module>core</module><module>mixed</module></modules></project>");
        file("app/settings.gradle", "include 'core'");
        file("app/core/pom.xml", "<project/>");
        file("app/core/build.gradle", "");
        file("app/mixed/pom.xml", "<project/>");
        assertEquals(List.of("GRADLE app"), builds("app/core"));
        assertEquals(List.of("MAVEN app/mixed"), builds("app/mixed"));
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
