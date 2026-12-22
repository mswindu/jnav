package dev.jnav.workspace;

import dev.jnav.build.BuildRoot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectClassesTest {
    @TempDir
    Path root;

    @Test
    void ownModulesAreRecognizedAndTheirClassesFoundBySourceFile() throws IOException {
        Files.writeString(root.resolve("pom.xml"), "<project><groupId>g</groupId><artifactId>parent</artifactId><version>1.0.0-SNAPSHOT</version></project>");
        Path api = Files.createDirectories(root.resolve("api"));
        Files.writeString(api.resolve("pom.xml"),
                "<project><parent><groupId>g</groupId><artifactId>parent</artifactId><version>1.0.0-SNAPSHOT</version></parent><artifactId>api</artifactId></project>");
        Path src = Files.createDirectories(api.resolve("src/main/java/g/dto"));
        Files.writeString(src.resolve("PageQuery.java"), "package g.dto; public record PageQuery(int page) {}");

        ProjectClasses pc = ProjectClasses.scan(List.of(new BuildRoot(root, BuildRoot.Kind.MAVEN)));

        assertTrue(pc.isModule(root, "g:api:1.0.0-SNAPSHOT"));
        assertFalse(pc.isModule(root.resolve("other"), "g:api:1.0.0-SNAPSHOT"));
        assertFalse(pc.isModule(root, "org.springframework:spring-web:7.0.0"));
        List<ProjectClasses.SourceFile> pageQuery = List.of(new ProjectClasses.SourceFile("g.dto.PageQuery", src.resolve("PageQuery.java")));
        assertEquals(pageQuery, pc.find("PageQuery"));
        assertEquals(pageQuery, pc.find("dto.PageQuery"));
        assertEquals(pageQuery, pc.find("PageQuery.page"));
        assertTrue(pc.find("RestClient").isEmpty());
    }

    /** A released version of an own module is a library, whose classes may be gone from the sources. */
    @Test
    void anotherVersionOfAModuleIsNotTheModule() throws IOException {
        Files.writeString(root.resolve("pom.xml"), "<project><groupId>g</groupId><artifactId>parent</artifactId><version>${revision}${changelist}</version>"
                + "<properties><revision>2.0</revision><changelist>-SNAPSHOT</changelist></properties></project>");
        module("inherited", "");
        module("own", "<version>3</version>");
        module("sameAsParent", "<version>${project.parent.version}</version>");
        module("fromOutside", "<version>${env.BUILD}</version>");
        module("ownProperty", "<version>${revision}</version><properties><revision>7</revision></properties>");

        ProjectClasses pc = ProjectClasses.scan(List.of(new BuildRoot(root, BuildRoot.Kind.MAVEN)));

        for (String module : List.of("g:inherited:2.0-SNAPSHOT", "g:own:3", "g:sameAsParent:2.0-SNAPSHOT", "g:ownProperty:7")) assertTrue(pc.isModule(root, module), module);
        for (String library : List.of("g:inherited:1.9", "g:own:2.0-SNAPSHOT", "g:sameAsParent:1.9", "g:fromOutside:1", "g:ownProperty:2.0")) {
            assertFalse(pc.isModule(root, library), library);
        }
    }

    private void module(String name, String version) throws IOException {
        Files.writeString(Files.createDirectories(root.resolve(name)).resolve("pom.xml"), "<project><parent><groupId>g</groupId>"
                + "<artifactId>parent</artifactId><version>${revision}${changelist}</version></parent><artifactId>" + name + "</artifactId>" + version + "</project>");
    }

    private ProjectClasses scan(String... files) throws IOException {
        for (String f : files) {
            Files.createDirectories(root.resolve(f).getParent());
            Files.writeString(root.resolve(f), "");
        }
        return ProjectClasses.scan(List.of(new BuildRoot(root, BuildRoot.Kind.GRADLE)));
    }

    @Test
    void theFilesOfAClassAreListedFromTheMainCodeToTheGeneratedOnes() throws IOException {
        ProjectClasses pc = scan("a/build/generated/com/app/Shop.java", "b/src/androidTest/java/com/app/Shop.java",
                "c/src/debug/java/com/app/Shop.java", "d/src/main/java/com/app/Shop.java");
        assertEquals(List.of("d", "c", "b", "a"), pc.find("Shop").stream().map(s -> root.relativize(s.file()).getName(0).toString()).toList());
    }

    @Test
    void foldersThatHoldNoSourcesOfTheProjectAreLeftOut() throws IOException {
        ProjectClasses pc = scan("out/src/main/java/com/app/Shop.java", "bin/src/main/java/com/app/Shop.java",
                ".claude/worktrees/x/src/main/java/com/app/Shop.java", "node_modules/x/src/main/java/com/app/Shop.java");
        assertEquals(List.of(), pc.find("Shop"));
    }

    @Test
    void theFolderOfAPackageIsFoundInGeneratedCodeToo() throws IOException {
        ProjectClasses pc = scan("build/generated/sources/x/com/app/db/QShop.java");
        assertEquals(root.resolve("build/generated/sources/x/com/app/db"), pc.folderOf("com.app.db"));
        assertNull(pc.folderOf("app.d"));
        assertNull(pc.folderOf("com.app"));
    }

    /** Another build of the workspace may use a released jar with this class. */
    @Test
    void theMainCodeIsThatOfOneBuild() throws IOException {
        ProjectClasses pc = scan("a/src/main/java/com/app/Shop.java", "a/src/test/java/com/app/Stub.java");
        assertTrue(pc.isMainClass(root.resolve("a"), "com.app.Shop"));
        assertFalse(pc.isMainClass(root.resolve("b"), "com.app.Shop"));
        assertFalse(pc.isMainClass(root.resolve("a"), "com.app.Stub"));
    }

    @Test
    void aPackageOrAMethodIsNotTakenForAFile() throws IOException {
        ProjectClasses pc = scan("src/main/java/com/app/Shop.java");
        assertEquals(1, pc.findInAnyPackage("org.other.Shop").size());
        assertEquals(List.of(), pc.findInAnyPackage("org.other.shop"));
    }

    /** POMs are read before the user trusts the project. */
    @Test
    void aPomWithADoctypeIsNotRead() throws IOException {
        Path file = Files.writeString(root.resolve("secret.txt"), "secret");
        Files.writeString(root.resolve("pom.xml"), "<!DOCTYPE project [<!ENTITY x SYSTEM \"" + file.toUri() + "\">]>"
                + "<project><groupId>g</groupId><artifactId>&x;</artifactId></project>");
        ProjectClasses pc = ProjectClasses.scan(List.of(new BuildRoot(root, BuildRoot.Kind.MAVEN)));
        assertFalse(pc.isModule(root, "g:secret:1"));
        assertFalse(pc.isModule(root, "g::1"));
    }
}
