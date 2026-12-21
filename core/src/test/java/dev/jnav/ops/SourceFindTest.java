package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ZipsAccess;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Searching inside a class or resource files instead of paging through them. */
class SourceFindTest {
    private static final String ENV = """
            package org.f;

            public class Env {
                private String name = "a.b";

                public String getProperty(String key) {
                    return resolve(key);
                }

                private String resolve(String key) {
                    return key == null || key.isEmpty() ? null : name;
                }

                public int size() {
                    return 1;
                }

                public static class Inner {
                    int count = 7;
                } static class Last extends Inner {}
            }
            """;

    @TempDir
    static Path base;
    private static Workspace ws;
    private static ClassIndex ix;

    @BeforeAll
    static void buildProject() throws IOException {
        StringBuilder many = new StringBuilder("package org.f;\n\npublic class Many {\n");
        for (int i = 0; i < 600; i++) many.append("    public int hit").append(i).append("() { return ").append(i).append("; }\n");
        Map<String, String> files = new LinkedHashMap<>();
        files.put("org/f/Env.java", ENV);
        files.put("org/f/Many.java", many + "}\n");
        files.put("org/f/SubEnv.java", "package org.f; public class SubEnv extends Env { }");
        files.put("org/f/Task.java", "package org.f; public class Task extends Thread { }");
        files.put("META-INF/one.properties", "# settings\na=1\nserver.port=80\n");
        files.put("META-INF/two.properties", "b=2\n");
        files.put("META-INF/line.json", "{" + "\"k\": 1, ".repeat(5_000) + "\"needle\": 2, " + "\"k\": 1, ".repeat(5_000) + "}");
        files.put("META-INF/logo.bin", "needle\0");
        for (int i = 0; i < 40; i++) files.put("META-INF/many/f" + i + ".txt", "x\nneedle " + i + "\n");
        Path lib = TestBuilds.jarWithSources(Files.createDirectories(base.resolve("repo")), "find-1.0", files);
        TestBuilds.build(base.resolve("project"), TestBuilds.mainDep("org.f:find:1.0", lib));
        ws = new Workspace(base.resolve("project"), false);
        ix = ws.index(Duration.ofSeconds(10));
    }

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private static String find(String name, String text, Integer from, Integer to) {
        return SourceOp.run(ix, ws, name, from, to, text, null, Style.MCP);
    }

    private static String find(String name, String text) {
        return find(name, text, null, null);
    }

    /** The numbers of the lines shown. */
    private static List<Integer> lines(String answer) {
        return answer.lines().filter(l -> l.matches(" *\\d+\\| .*|\\s*\\d+\\| ?")).map(l -> Integer.valueOf(l.substring(0, l.indexOf('|')).strip())).toList();
    }

    @Test
    void matchingLinesAreShownWithTheirNeighbours() {
        String out = find("org.f.Env", "isEmpty");
        assertTrue(out.startsWith("org/f/Env.java — source (sources.jar), from org.f:find:1.0 (build: project)\n1 of 21 lines contains \"isEmpty\":\n"), out);
        assertEquals(List.of(9, 10, 11, 12, 13), lines(out));
        assertTrue(out.contains("11|         return key == null || key.isEmpty() ? null : name;\n"), out);
    }

    @Test
    void placesApartAreSeparatedAndNearOnesAreNot() {
        String out = find("org.f.Env", "resolve");
        assertTrue(out.contains("2 of 21 lines contain \"resolve\":"), out);
        assertEquals(List.of(5, 6, 7, 8, 9, 10, 11, 12), lines(out));
        assertFalse(out.contains("\n...\n"), out);

        out = find("org.f.Env", "return 1|private String name");
        assertEquals(List.of(2, 3, 4, 5, 6, 13, 14, 15, 16, 17), lines(out));
        assertTrue(out.contains(" 6|     public String getProperty(String key) {\n...\n13| "), out);
    }

    /** As agents write it for grep. */
    @Test
    void alternativesAndEscapesOfGrepAreUnderstood() {
        for (String text : new String[] {"SIZE()|count =", "size()\\|count =", "size\\(\\)|count =", "\\bsize\\b|count.*7", "size|count|"}) {
            String out = find("org.f.Env", text);
            assertTrue(out.contains("2 of 21 lines contain "), text + ": " + out);
            assertTrue(out.contains("public int size()") && out.contains("int count = 7;"), text + ": " + out);
        }
    }

    /** The dot is a dot, and || is Java, not two alternatives. */
    @Test
    void codeIsSearchedAsItIs() {
        assertTrue(find("org.f.Env", "a.b").contains("1 of 21 lines contains"));
        assertTrue(find("org.f.Env", "null || key").contains("1 of 21 lines contains"));
    }

    @Test
    void nothingFoundIsSaid() {
        String out = find("org.f.Env", "setProperty");
        assertTrue(out.contains("\nNone of the 21 lines contains \"setProperty\" (searched as plain text in any case; a|b finds either).\n"), out);
        assertEquals(List.of(), lines(out));
        assertFalse(out.contains("may be incomplete"), out);
    }

    /** What a class inherits is in another file: without a word of it "none" would sound like "nowhere". */
    @Test
    void whereNothingIsFoundTheSuperclassIsNamed() {
        String out = find("org.f.SubEnv", "getProperty");
        assertTrue(out.contains("SubEnv extends org.f.Env, whose code is in another file: java_source(\"org.f.Env\", find=\"getProperty\")\n"), out);
        assertTrue(find("org.f.Task", "getPriority").contains("java_source(\"java.lang.Thread\", find=\"getPriority\")"));
        assertFalse(find("org.f.Env", "nowhere").contains("extends"));
        assertFalse(find("org.f.Env.Last", "nowhere").contains("whose code"), "it is in the same file");
        assertFalse(find("org.f.SubEnv", "class").contains("whose code"));
    }

    @Test
    void theLinesLimitTheSearch() {
        assertTrue(find("org.f.Env", "return", 8, 12).contains("1 of the lines 8-12 contains \"return\":"));
        assertTrue(find("org.f.Env", "size", 1, 5).contains("None of the lines 1-5 contains \"size\""));
        // neighbours may lie outside
        assertEquals(List.of(9, 10, 11, 12, 13), lines(find("org.f.Env", "return", 11, 11)));
    }

    /** The code around a nested class is where it is used. */
    @Test
    void forANestedClassTheWholeFileIsSearched() {
        assertTrue(find("org.f.Env.Inner", "getProperty").contains("1 of 21 lines contains"));
    }

    @Test
    void ofManyMatchesTheOthersAreCountedAndReachable() {
        String out = find("org.f.Many", "hit");
        assertTrue(out.contains("600 of 604 lines contain \"hit\":"), out);
        assertTrue(out.length() < 9_000, "length " + out.length());
        assertFalse(out.contains("\n...\n"), out);
        int next = lines(out).size() + 4;
        assertTrue(out.contains("... " + (604 - next) + " more: java_source(\"org.f.Many\", find=\"hit\", from_line=" + next + ")\n"),
                out.substring(out.length() - 200));
        assertEquals(next, lines(find("org.f.Many", "hit", next, null)).get(0));
    }

    @Test
    void aFileOfAJarIsSearched() {
        String out = find("META-INF/one.properties", "PORT");
        assertTrue(out.contains("== META-INF/one.properties  (org.f:find:1.0 (build: project))\n1 of 3 lines contains \"PORT\":\n1| # settings\n2| a=1\n3| server.port=80\n"), out);
    }

    @Test
    void ofManyFilesOnlyThoseWithTheTextAreShown() {
        String out = find("META-INF/*.properties", "server");
        assertTrue(out.startsWith("2 files match 'META-INF/*.properties', 1 of them contains \"server\".\n"), out);
        assertFalse(out.contains("two.properties"), out);

        out = find("META-INF/*.properties", "nowhere");
        assertTrue(out.startsWith("2 files match 'META-INF/*.properties', none of them contains \"nowhere\""), out);
    }

    @Test
    void theOtherFilesWithTheTextAreNamed() {
        String out = find("META-INF/many/*", "needle");
        assertTrue(out.startsWith("40 files match 'META-INF/many/*', 40 of them contain \"needle\".\n"), out);
        assertTrue(out.contains("f0.txt") && out.contains("f39.txt"), out);
        assertTrue(out.length() < 9_000, "length " + out.length());
    }

    @Test
    void aBinaryFileIsNotSearched() {
        String out = find("META-INF/logo.bin", "needle");
        assertTrue(out.contains("(binary file, 7 bytes, not searched)"), out);
        out = find("META-INF/logo.*", "needle");
        assertTrue(out.contains("(binary file, 7 bytes, not searched)"), out);
        out = find("META-INF/*", "needle");
        assertTrue(out.startsWith("4 files match 'META-INF/*', 1 of them contains \"needle\".\n1 binary file was not searched.\n"), out);
    }

    /** Of a file in one line the place is shown, not the line. */
    @Test
    void aLongLineIsCutAroundTheText() {
        String out = find("META-INF/line.json", "needle");
        assertTrue(out.contains("\"needle\": 2"), out);
        assertTrue(out.length() < 1_000, "length " + out.length());
        assertTrue(out.contains("(line 1 has 80015 characters)"), out);
    }

    @Test
    void anEmptyTextIsNoSearch() {
        assertTrue(find("org.f.Env", " ").contains("Lines 1-21 of 21:"));
        assertTrue(find("org.f.Env", "|").contains("1 of 21 lines contains \"|\""));
        assertTrue(find("META-INF/two.properties", "|").contains("None of the 1 lines contains \"|\""));
    }

    @Test
    void theRestOfALongClassNamesTheSearch() {
        String out = SourceOp.run(ix, ws, "org.f.Many", null, null, null, null, Style.CLI);
        assertTrue(out.contains("More: jnav source \"org.f.Many\" 301 600. To search in the file: --find \"<text>\"\n"), out.substring(out.length() - 300));
    }
}
