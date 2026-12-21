package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ZipsAccess;
import dev.jnav.source.DecompilerAccess;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** What the outline of an enum says about its constants. No enum here has sources, and none is short enough to be shown whole. */
class EnumConstantsTest {
    @TempDir
    Path dir;

    @AfterEach
    void closeJars() throws InterruptedException {
        DecompilerAccess.reset();
        ZipsAccess.closeAll();
    }

    /** The outline of {@code enum Feature} with this body; methods make it too long to be shown whole. */
    private String outline(String body) throws IOException {
        StringBuilder methods = new StringBuilder();
        for (int i = 0; i < 90; i++) methods.append("public String filler").append(i).append("(String s) { return s + ").append(i).append("; }\n");
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), "enums-1.0", Map.of(
                "org/e/Feature.java", "package org.e; public enum Feature {\n" + body + "\n" + methods + "}",
                "org/e/Kind.java", "package org.e; public enum Kind { X, Y }"));
        TestBuilds.build(dir.resolve("project"), TestBuilds.mainDep("org.e:enums:1.0", jar));
        Workspace ws = new Workspace(dir.resolve("project"), false);
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, "org.e.Feature", false, Style.CLI);
    }

    private String constants(String body) throws IOException {
        return outline(body).lines().filter(l -> l.startsWith("Enum constants")).findFirst().orElse("none");
    }

    /** The default of a setting is what an agent looks it up for. */
    @Test
    void literalArgumentsAreShown() throws IOException {
        assertEquals("Enum constants (boolean): FAIL_ON_NULL(true), USE_INDEX(false)",
                constants("FAIL_ON_NULL(true), USE_INDEX(false); Feature(boolean b) {}"));
    }

    @Test
    void literalsLookAsInJava() throws IOException {
        assertEquals("Enum constants (int, long, char, double, float, String, Class<?>, byte): "
                        + "A(-1, 3600000L, 'x', 0.5, 2.0f, \"a \\\"b\\\"\", String.class, 7), B(100000, 0L, '\\n', 1.0, 0.0f, null, int[].class, -128)",
                constants("A(-1, 3_600_000L, 'x', 0.5, 2f, \"a \\\"b\\\"\", String.class, (byte) 7),"
                        + "B(100_000, 0, '\\n', 1, 0, null, int[].class, (byte) -128);\n"
                        + "Feature(int i, long l, char c, double d, float f, String s, Class<?> t, byte b) {}"));
    }

    @Test
    void constantsWithoutArgumentsAreOnlyNamed() throws IOException {
        assertEquals("Enum constants: A, B", constants("A, B;"));
    }

    /** A value that has to be computed is not known; that there is one is said if the others are shown. */
    @Test
    void argumentsThatAreNoLiteralsAreLeftOut() throws IOException {
        assertEquals("Enum constants (int): A(1), B(...), C(3), D(...)",
                constants("A(1), B(Integer.getInteger(\"x\", 2)), C(3), D(new int[] {4}.length); Feature(int n) {}"));
    }

    @Test
    void ifNoArgumentIsKnownThereAreOnlyNames() throws IOException {
        assertEquals("Enum constants: A, B", constants("A(Kind.X), B(Kind.Y); Feature(Kind k) {}"));
    }

    /** The literals of the inner object look like the start of the constant's own. */
    @Test
    void literalsOfAnObjectInTheArgumentsAreNotTaken() throws IOException {
        assertEquals("Enum constants (Feature.Helper, int): A(...), B(null, 6)",
                constants("A(new Helper(\"x\", 1, 2), 5), B(null, 6); Feature(Helper h, int n) {}\n"
                        + "static class Helper { Helper(String s, int a, int b) {} }"));
    }

    @Test
    void aConditionIsNoLiteral() throws IOException {
        assertEquals("Enum constants (int): A(...), B(2)",
                constants("A(System.nanoTime() > 0 ? 1 : 5), B(2); Feature(int n) {}"));
    }

    /** Without one constructor for all there is no list of parameters that would be true for each. */
    @Test
    void ofSeveralConstructorsNoneIsNamed() throws IOException {
        assertEquals("Enum constants: A, B(1), C(\"c\")",
                constants("A, B(1), C(\"c\"); Feature() {} Feature(int n) {} Feature(String s) {}"));
    }

    @Test
    void aConstantWithABodyHasItsArguments() throws IOException {
        assertEquals("Enum constants (int): A(1), B(2)",
                constants("A(1) { @Override public String filler0(String s) { return s; } }, B(2); Feature(int n) {}"));
    }

    @Test
    void longArgumentsAreLeftOut() throws IOException {
        assertEquals("Enum constants (String): A(...), B(\"short\")",
                constants("A(\"" + "long ".repeat(30) + "\"), B(\"short\"); Feature(String s) {}"));
    }

    /** With the arguments the list of a big enum would be several times as long. */
    @Test
    void ofManyConstantsWithLongArgumentsOnlyTheNamesAreShown() throws IOException {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 100; i++) body.append(i == 0 ? "" : ", ").append("CONSTANT_").append(i).append("(\"a text of forty characters or so, no. ").append(i).append("\")");
        String line = constants(body + "; Feature(String s) {}");
        assertEquals("Enum constants: CONSTANT_0, CONSTANT_1, ", line.substring(0, 40));
        assertEquals(", CONSTANT_79, ... (100 total)", line.substring(line.length() - 30));
    }

    /** values() has no code to show, and an agent that sees the constants needs no example. */
    @Test
    void noNextStepIsNamed() throws IOException {
        String out = outline("A(true); Feature(boolean b) {}");
        assertFalse(out.contains("Next:"), out);
    }
}
