package dev.jnav.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** What the cache key of a build's dependency list depends on: build files yes, IDE and tool output no. */
class BuildInputsTest {
    @TempDir
    Path dir;

    private static Path write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    private BuildRoot gradle() throws IOException {
        write(dir.resolve("settings.gradle"), "include 'app'\n");
        write(dir.resolve("build.gradle"), "// root\n");
        write(dir.resolve("app/build.gradle"), "// app\n");
        write(dir.resolve("buildSrc/build.gradle.kts"), "plugins { `kotlin-dsl` }\n");
        write(dir.resolve("buildSrc/src/main/kotlin/Conventions.kt"), "// conventions\n");
        return new BuildRoot(dir, BuildRoot.Kind.GRADLE);
    }

    private BuildRoot maven() throws IOException {
        write(dir.resolve("pom.xml"), "<project><modules><module>core</module></modules></project>\n");
        write(dir.resolve("core/pom.xml"), "<project/>\n");
        write(dir.resolve(".mvn/maven.config"), "-B\n");
        return new BuildRoot(dir, BuildRoot.Kind.MAVEN);
    }

    /** The key is the same after the change. */
    private static void same(BuildRoot root, Path file, String text) throws IOException {
        String before = BuildInputs.key(root);
        write(file, text);
        assertEquals(before, BuildInputs.key(root), file + " changed the key");
    }

    /** The key differs after the change. */
    private static void differs(BuildRoot root, Path file, String text) throws IOException {
        String before = BuildInputs.key(root);
        write(file, text);
        assertNotEquals(before, BuildInputs.key(root), file + " did not change the key");
    }

    @Test
    void classesAnIdeCompiledIntoBinOfBuildSrcAreNotInputs() throws IOException {
        BuildRoot root = gradle();
        same(root, dir.resolve("buildSrc/bin/main/Conventions.class"), "compiled by VS Code / Buildship");
        same(root, dir.resolve("buildSrc/bin/Conventions.class"), "compiled by Eclipse");
    }

    @Test
    void kotlinSessionFilesOfBuildSrcAreNotInputs() throws IOException {
        BuildRoot root = gradle();
        same(root, dir.resolve("buildSrc/.kotlin/sessions/kotlin-compiler-1.salive"), "");
    }

    @Test
    void filesInDotDirectoriesAreNotInputs() throws IOException {
        same(gradle(), dir.resolve(".vscode/tasks.gradle"), "// editor");
    }

    @Test
    void aPomOfACiConfigurationIsNotAnInput() throws IOException {
        same(maven(), dir.resolve(".teamcity/pom.xml"), "<project/>");
    }

    @Test
    void aModuleNamedBinIsAnInput() throws IOException {
        BuildRoot root = gradle();
        write(dir.resolve("bin/build.gradle"), "// a module named bin\n");
        differs(root, dir.resolve("bin/build.gradle"), "// changed\n");
    }

    @Test
    void mavenDirectoryFilesAreInputs() throws IOException {
        BuildRoot root = maven();
        differs(root, dir.resolve(".mvn/maven.config"), "-B -Pcorp\n");
        differs(root, dir.resolve(".mvn/jvm.config"), "-Denv=ci\n"); // read by the walk only, not by MavenSetup
        differs(root, dir.resolve(".mvn/extensions.xml"), "<extensions/>\n");
        differs(root, dir.resolve(".mvn/wrapper/maven-wrapper.properties"), "distributionUrl=x\n");
    }

    @Test
    void versionCatalogsAndTheWrapperAreInputs() throws IOException {
        BuildRoot root = gradle();
        differs(root, dir.resolve("gradle/libs.versions.toml"), "[versions]\n");
        differs(root, dir.resolve("gradle/wrapper/gradle-wrapper.properties"), "distributionUrl=x\n");
    }

    @Test
    void aProjectNestedInABinDirectoryWithoutABuildFileIsAnInput() throws IOException {
        BuildRoot root = gradle();
        write(dir.resolve("bin/cli/build.gradle"), "// include 'bin:cli'\n");
        differs(root, dir.resolve("bin/cli/build.gradle"), "// changed\n");
    }

    @Test
    void aMavenModuleInABinDirectoryIsAnInput() throws IOException {
        BuildRoot root = maven();
        write(dir.resolve("bin/tool/pom.xml"), "<project/>\n");
        differs(root, dir.resolve("bin/tool/pom.xml"), "<project><!-- changed --></project>\n");
    }

    @Test
    void anIncludedBuildInAnUnknownDotDirectoryIsAnInput() throws IOException {
        BuildRoot root = gradle();
        write(dir.resolve(".build-logic/build.gradle"), "// includeBuild '.build-logic'\n");
        differs(root, dir.resolve(".build-logic/build.gradle"), "// changed\n");
    }

    @Test
    void aBinDirectoryAmongBuildLogicSourcesIsAnInput() throws IOException {
        differs(gradle(), dir.resolve("buildSrc/src/main/resources/bin/run.sh"), "echo changed\n");
    }

    @Test
    void buildLogicSourcesAreInputs() throws IOException {
        differs(gradle(), dir.resolve("buildSrc/src/main/kotlin/Conventions.kt"), "// changed conventions\n");
    }

    @Test
    void addingRemovingOrRenamingABuildFileChangesTheKey() throws IOException {
        BuildRoot root = gradle();
        differs(root, dir.resolve("lib/build.gradle"), "// new module\n");

        String before = BuildInputs.key(root);
        Files.delete(dir.resolve("lib/build.gradle"));
        assertNotEquals(before, BuildInputs.key(root));

        before = BuildInputs.key(root);
        Files.move(dir.resolve("app/build.gradle"), dir.resolve("app/build.gradle.kts"));
        assertNotEquals(before, BuildInputs.key(root));
    }

    @Test
    void sourcesAreNotInputs() throws IOException {
        same(gradle(), dir.resolve("app/src/main/java/App.java"), "class App {}");
    }
}
