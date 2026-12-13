package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ZipsAccess;
import dev.jnav.source.DecompilerAccess;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A query for a short class shows its whole code instead of the list of members. */
class WholeClassTest {
    private static final String LEG = """
            /* Copyright of the library */
            package org.lib;

            import java.time.Duration;
            import java.util.ArrayList;

            /** One part of a flight. */
            public final class Leg {
                private long micros;

                /** In microseconds. */
                public Leg lasting(long micros) {
                    this.micros = micros;
                    return this;
                }

                Duration lasted() {
                    return cut(Duration.ofNanos(micros * 1000));
                }

                private static Duration cut(Duration d) {
                    return d.isNegative() ? Duration.ZERO : d;
                }

                public record Point(int x, int y) {
                    public Point {
                        if (x < 0) throw new IllegalArgumentException("x");
                    }
                }

                public enum State { UP, DOWN }
            }
            """;

    @TempDir
    Path dir;

    @AfterEach
    void cleanUp() throws InterruptedException {
        DecompilerAccess.reset();
        ZipsAccess.closeAll();
    }

    /** A project whose only dependency is this jar. */
    private String lookup(Path jar, String query) throws IOException {
        Path project = dir.resolve("project");
        TestBuilds.build(project, TestBuilds.mainDep("org.lib:lib:1.0", jar));
        Workspace ws = new Workspace(project, false);
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.CLI);
    }

    private static void assertMemberList(String out) {
        assertTrue(out.contains("(public and protected members; private ones with all_members=true)"), out);
        assertTrue(out.contains("Next: jnav lookup "), out);
        assertFalse(out.contains("The whole class"), out);
    }

    @Test
    void theSourceOfAShortClassIsShownWithItsImportsAndPrivateMembers() throws IOException {
        String out = lookup(TestBuilds.jarWithSources(dir, "lib-1.0", Map.of("org/lib/Leg.java", LEG)), "Leg");
        assertTrue(out.startsWith("public final class Leg\nFull name: org.lib.Leg\nFrom: org.lib:lib:1.0"), out);
        assertTrue(out.contains("Code: source (sources.jar)\nThe whole class, private members too:\n"), out);
        assertTrue(out.contains("import java.util.ArrayList;\n// org/lib/Leg.java, lines 7-32\n"), out);
        assertTrue(out.contains("/** One part of a flight. */\npublic final class Leg {"), out);
        assertTrue(out.contains("    private static Duration cut(Duration d) {"), out);
        assertFalse(out.contains("Copyright"), out);
        // nothing is left to look up
        assertFalse(out.contains("Methods (") || out.contains("Next:") || out.contains("all_members"), out);
    }

    @Test
    void aShortClassWithoutSourcesIsDecompiled() throws IOException {
        String out = lookup(TestBuilds.jar(dir, "lib-1.0", Map.of("org/lib/Leg.java", LEG)), "Leg");
        assertTrue(out.contains("Code: decompiled (") && out.contains("The whole class"), out);
        assertTrue(out.contains("micros * 1000") || out.contains("this.micros * 1000L"), out);
    }

    @Test
    void aNestedClassIsShownWithoutTheClassAroundIt() throws IOException {
        Path jar = TestBuilds.jarWithSources(dir, "lib-1.0", Map.of("org/lib/Leg.java", LEG));
        String record = lookup(jar, "Leg.Point");
        assertTrue(record.contains("The whole class") && record.contains("\npublic record Point(int x, int y) {\n"), record);
        assertFalse(record.contains("lasting"), record);
        String constants = lookup(jar, "Leg.State");
        assertTrue(constants.contains("\npublic enum State { UP, DOWN }\n"), constants);
    }

    @Test
    void aLongClassIsListedByMembers() throws IOException {
        StringBuilder big = new StringBuilder("package org.lib; public class Big {\n    private int secret() { return 1; }\n");
        for (int i = 0; i < 60; i++) big.append("    public int method").append(i).append("(String name) { return name.length() + ").append(i).append("; }\n");
        String out = lookup(TestBuilds.jarWithSources(dir, "lib-1.0", Map.of("org/lib/Big.java", big + "}")), "Big");
        assertTrue(out.contains("Methods (60):"), out);
        assertFalse(out.contains("secret()"), out);
        assertMemberList(out);
    }

    /** Lombok and annotation processors: the source alone would look as if these methods did not exist. */
    @Test
    void aClassWithMethodsThatItsSourceDoesNotHaveIsListedByMembers() throws IOException {
        Path jar = TestBuilds.jar(dir, "lib-1.0", Map.of("org/lib/Chat.java",
                "package org.lib; public class Chat { private String id; public String getId() { return id; } }"));
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(dir.resolve("lib-1.0-sources.jar")))) {
            out.putNextEntry(new JarEntry("org/lib/Chat.java"));
            out.write("package org.lib; @lombok.Getter public class Chat { private String id; }".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        String out = lookup(jar, "Chat");
        assertTrue(out.contains("public String getId()"), out);
        assertMemberList(out);
    }

    @Test
    void aFailedDecompilationLeavesTheMemberList() throws IOException {
        DecompilerAccess.use((container, top) -> {
            throw new IllegalStateException("cannot decompile");
        });
        assertMemberList(lookup(TestBuilds.jar(dir, "lib-1.0", Map.of("org/lib/Leg.java", LEG)), "Leg"));
    }

    @Test
    void aSlowDecompilationLeavesTheMemberList() throws IOException {
        CountDownLatch end = new CountDownLatch(1);
        DecompilerAccess.use((container, top) -> {
            end.await();
            return null;
        });
        try {
            long start = System.nanoTime();
            assertMemberList(lookup(TestBuilds.jar(dir, "lib-1.0", Map.of("org/lib/Leg.java", LEG)), "Leg"));
            assertTrue(System.nanoTime() - start < Duration.ofSeconds(15).toNanos(), "waited as long as for a member's code");
        } finally {
            end.countDown();
        }
    }

    @Test
    void jdkClassesAreListedByMembers() throws IOException {
        // their members carry marks such as "NOT available in Java 17", which the code does not have
        assertMemberList(lookup(TestBuilds.jar(dir, "lib-1.0", Map.of("org/lib/Leg.java", LEG)), "java.util.function.Supplier"));
    }
}
