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
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectClassesTest {
    @TempDir
    Path root;

    @Test
    void ownModulesAreRecognizedAndTheirClassesFoundBySourceFile() throws IOException {
        Files.writeString(root.resolve("pom.xml"), "<project><groupId>g</groupId><artifactId>parent</artifactId></project>");
        Path api = Files.createDirectories(root.resolve("api"));
        Files.writeString(api.resolve("pom.xml"),
                "<project><parent><groupId>g</groupId><artifactId>parent</artifactId></parent><artifactId>api</artifactId></project>");
        Path src = Files.createDirectories(api.resolve("src/main/java/g/dto"));
        Files.writeString(src.resolve("PageQuery.java"), "package g.dto; public record PageQuery(int page) {}");

        ProjectClasses pc = ProjectClasses.scan(List.of(new BuildRoot(root, BuildRoot.Kind.MAVEN)));

        assertTrue(pc.isModule(root, "g:api:1.0.0-SNAPSHOT"));
        assertFalse(pc.isModule(root.resolve("other"), "g:api:1.0.0-SNAPSHOT"));
        assertFalse(pc.isModule(root, "org.springframework:spring-web:7.0.0"));
        assertEquals(List.of("g.dto.PageQuery"), pc.find("PageQuery"));
        assertEquals(List.of("g.dto.PageQuery"), pc.find("dto.PageQuery"));
        assertEquals(List.of("g.dto.PageQuery"), pc.find("PageQuery.page"));
        assertTrue(pc.find("RestClient").isEmpty());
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
