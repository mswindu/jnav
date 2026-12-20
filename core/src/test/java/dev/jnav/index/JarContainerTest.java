package dev.jnav.index;

import dev.jnav.TestBuilds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JarContainerTest {
    @TempDir
    Path dir;

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    /** A jar with raw entries (no {@code .java} files, they would be compiled): listing it does not parse class files. */
    private static Path jar(Path in, String name, Map<String, String> entries) throws IOException {
        return TestBuilds.jar(Files.createDirectories(in), name, entries);
    }

    private static final String A = "package org.lib; public class A {}";
    private static final String B = "package org.lib; public class B {}";

    @Test
    void jarRebuiltOnDiskIsReadAgain() throws IOException {
        Path jar = TestBuilds.jarWithSources(dir.resolve("repo"), "lib-1.0", Map.of("org/lib/A.java", A));
        JarContainer c = JarContainer.of(jar, "org.lib:lib:1.0", null);
        List<String> before = c.classNames();
        assertFalse(c.refreshIfChanged());
        assertSame(before, c.classNames());

        TestBuilds.replaceJar(jar, Map.of("org/lib/A.java", A, "org/lib/B.java", B, "META-INF/b.properties", "b=1\n"));
        assertTrue(c.refreshIfChanged());
        // the first call after the reset may be any of them: none returns null
        assertEquals(List.of("META-INF/b.properties"), c.resourceNames());
        assertFalse(c.broken());
        List<String> after = c.classNames();
        assertNotSame(before, after);
        assertEquals(List.of("org/lib/A", "org/lib/B"), after);

        assertFalse(c.refreshIfChanged());
        assertSame(after, c.classNames());
    }

    @Test
    void sameFileWithOtherCoordinatesIsAnotherContainer() throws IOException {
        Path jar = jar(dir, "tool", Map.of("org/x/Tool.class", "raw"));
        JarContainer a = JarContainer.of(jar, "com.a:tool:1", null);
        JarContainer b = JarContainer.of(jar, "com.b:tool:2", null);

        assertSame(a, JarContainer.of(jar, "com.a:tool:1", null));
        assertNotSame(a, b);
        assertEquals("com.a:tool:1", a.label());
        assertEquals("com.b:tool:2", b.label());
        assertEquals(List.of("org/x/Tool"), b.classNames());
    }

    @Test
    void sourcesJarNextToTheJarIsFound() throws IOException {
        Path jar = TestBuilds.jarWithSources(dir, "lib-1.0", Map.of("org/lib/A.java", "package org.lib; class A {}"));

        JarContainer c = JarContainer.of(jar, "org.lib:lib:1.0", null);
        assertEquals(dir.resolve("lib-1.0-sources.jar"), c.sourcesJar());
        assertEquals("sources.jar", c.sourceOrigin());
        assertEquals("package org.lib; class A {}", c.readSource("org/lib", "A.java"));
    }

    @Test
    void sourcesJarInASiblingHashDirectoryIsFound() throws IOException {
        // Gradle cache: files-2.1/<group>/<artifact>/<version>/<hash>/<file>, one hash directory per file
        Path version = dir.resolve("files-2.1/org.lib/lib/1.0");
        Path jar = jar(version.resolve("1a2b"), "lib-1.0", Map.of("org/lib/A.class", "x"));
        Path sources = jar(version.resolve("3c4d"), "lib-1.0-sources", Map.of("org/lib/A.txt", "x"));

        assertEquals(sources, JarContainer.of(jar, "org.lib:lib:1.0", null).sourcesJar());
    }

    @Test
    void jarWithoutSourcesHasNone() throws IOException {
        Path jar = jar(dir.resolve("repo/1a2b"), "lib-1.0", Map.of("org/lib/A.class", "x"));
        jar(dir.resolve("repo/3c4d"), "other-1.0-sources", Map.of("org/lib/A.txt", "x"));

        JarContainer c = JarContainer.of(jar, "org.lib:lib:1.0", null);
        assertNull(c.sourcesJar());
        assertNull(c.sourceOrigin());
        assertNull(c.readSource("org/lib", "A.java"));
    }

    @Test
    void moduleInfoAndEntriesLeavingTheJarAreNotListed() throws IOException {
        Path jar = jar(dir, "lib-1.0", Map.of(
                "org/lib/A.class", "x",
                "org/lib/A$Inner.class", "x",
                "module-info.class", "x",
                "META-INF/versions/11/module-info.class", "x",
                "org/lib/package-info.class", "x",
                "../evil/B.class", "x",
                "../evil.properties", "x",
                "META-INF/lib.properties", "a=1"));

        JarContainer c = JarContainer.of(jar, "org.lib:lib:1.0", null);
        assertEquals(List.of("org/lib/A", "org/lib/A$Inner"), c.classNames().stream().sorted().toList());
        assertEquals(List.of("META-INF/lib.properties"), c.resourceNames());
        assertFalse(c.broken());
    }

    @Test
    void fileThatIsNotAZipIsBroken() throws IOException {
        Path jar = Files.writeString(dir.resolve("bad-1.jar"), "not a zip");
        JarContainer c = JarContainer.of(jar, "org.bad:bad:1", null);
        assertTrue(c.broken());
        assertEquals(List.of(), c.classNames());
    }

    /** {@code gradleApi()} carries relocated copies of Jackson, Guava and others: nobody may import them. */
    @Test
    void theLibrariesInsideTheGradleApiAreNotListed() throws IOException {
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("gradle")), "gradle-api-9", Map.of(
                "org/gradle/api/Project.java", "package org.gradle.api; public interface Project {}",
                "org/gradle/internal/impldep/com/acme/ObjectMapper.java",
                "package org.gradle.internal.impldep.com.acme; public class ObjectMapper {}"));
        assertEquals(List.of("org/gradle/api/Project"), JarContainer.of(jar, "gradle-api-9.jar", null).classNames());
    }
}
