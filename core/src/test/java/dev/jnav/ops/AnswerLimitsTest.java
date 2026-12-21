package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An answer that does not show everything says so, with true numbers and a call that shows more. */
class AnswerLimitsTest {
    @TempDir
    Path dir;

    @AfterEach
    void closeJars() throws InterruptedException {
        DecompilerAccess.reset();
        ZipsAccess.closeAll();
    }

    private Workspace projectWith(List<Map<String, String>> jars) throws IOException {
        Path own = Files.createTempDirectory(dir, "test");
        List<Artifact> artifacts = new ArrayList<>();
        for (Map<String, String> files : jars) {
            String name = "lib" + artifacts.size();
            Path jar = TestBuilds.jarWithSources(Files.createDirectories(own.resolve(name)), name + "-1.0", files);
            artifacts.add(TestBuilds.mainDep("org.x:" + name + ":1.0", jar));
        }
        TestBuilds.build(own.resolve("project"), artifacts.toArray(Artifact[]::new));
        return new Workspace(own.resolve("project"), false);
    }

    /** {@code count} packages, each with {@code public class Gizmo} that has this body. */
    private Workspace gizmos(int count, String body) throws IOException {
        return projectWith(List.of(gizmoFiles(0, count, body)));
    }

    private static Map<String, String> gizmoFiles(int from, int to, String body) {
        Map<String, String> files = new LinkedHashMap<>();
        for (int i = from; i < to; i++) {
            files.put("org/p%03d/Gizmo.java".formatted(i), "package org.p%03d; public class Gizmo { %s }".formatted(i, body));
        }
        return files;
    }

    private static String lookup(Workspace ws, String query) {
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.CLI);
    }

    private static String source(Workspace ws, String name, Integer from, Integer to, String artifact) {
        return SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, name, from, to, null, artifact, Style.CLI);
    }

    private static String explain(Workspace ws, String output) {
        return ExplainError.run(ws.index(Duration.ofSeconds(10)), ws, output, Style.CLI);
    }

    private static long rows(String answer) {
        return answer.lines().filter(l -> l.startsWith("- ")).count();
    }

    /** The query after "e.g." in the sentence about classes that are not listed. */
    private static String example(String answer) {
        Matcher m = Pattern.compile("To see another one, give its full name, e\\.g\\. jnav lookup \"([^\"]*)\"").matcher(answer);
        assertTrue(m.find(), answer);
        return m.group(1);
    }

    // ---- a member of many classes with the same name ----

    @Test
    void classesThatDeclareTheMemberButAreNotListedAreCounted() throws IOException {
        Workspace ws = gizmos(30, "public void build() {}");
        String out = lookup(ws, "Gizmo.build");
        assertEquals(25, rows(out), out);
        assertTrue(out.contains("5 more classes named 'Gizmo' declare it.\n"), out);
        assertTrue(lookup(ws, example(out)).startsWith("Method " + example(out)), out);
        assertFalse(out.contains("- " + example(out).replace(".build", " ")), "already listed: " + out);
    }

    @Test
    void aCompleteListOfClassesSaysNothingAboutLimits() throws IOException {
        String out = lookup(gizmos(25, "public void build() {}"), "Gizmo.build");
        assertEquals(25, rows(out), out);
        assertFalse(out.contains("more") || out.contains("Only the first") || out.contains("another one"), out);
    }

    @Test
    void theExampleNamesANestedClassInFull() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        for (int i = 10; i < 40; i++) {
            files.put("org/n/Outer" + i + ".java", "package org.n; public class Outer" + i + " { public static class Gizmo { public Gizmo(int a) {} } }");
        }
        Workspace ws = projectWith(List.of(files));
        String out = lookup(ws, "new Gizmo");
        assertTrue(out.contains("5 more classes named 'Gizmo' declare it.\n"), out);
        assertTrue(example(out).startsWith("new org.n.Outer"), out);
        assertTrue(lookup(ws, example(out)).startsWith("Constructor of org.n.Outer"), out);
    }

    @Test
    void parameterTypesFindTheClassBeyondTheListedOnes() throws IOException {
        Map<String, String> files = gizmoFiles(0, 30, "public void build() {}");
        files.putAll(gizmoFiles(30, 31, "public void build(String s) {}"));
        String out = lookup(projectWith(List.of(files)), "Gizmo.build(String)");
        assertTrue(out.startsWith("Method org.p030.Gizmo.build"), out);
    }

    @Test
    void classesThatWereNotReadAreCounted() throws IOException {
        String declared = lookup(gizmos(410, "public void build() {}"), "Gizmo.build");
        assertTrue(declared.contains("At least 375 more classes named 'Gizmo' declare it. Only the first 400 of 410 classes named 'Gizmo' were checked.\n"), declared);

        Workspace ws = gizmos(410, "public void other() {}");
        String missing = lookup(ws, "Gizmo.build");
        assertTrue(missing.startsWith("None of the 25 checked classes named 'Gizmo' has a member 'build'"), missing);
        assertTrue(missing.contains("Only the first 25 of 410 classes named 'Gizmo' were checked.\n"), missing);
        assertTrue(missing.contains("... and 400 more\n"), missing);
        assertFalse(missing.contains("but none has"), missing);
    }

    @Test
    void classesThatMayInheritTheMemberAreNamed() throws IOException {
        Workspace ws = projectWith(List.of(Map.of(
                "org/a/Thing.java", "package org.a; public class Thing { public int size() { return 1; } }",
                "org/b/Thing.java", "package org.b; public class Thing extends org.a.Thing {}")));
        String out = lookup(ws, "Thing.size");
        assertTrue(out.startsWith("Method org.a.Thing.size"), out);
        assertTrue(out.endsWith("\nInherited by 1 other class named 'Thing': org.b.Thing.\n"), out);
        assertFalse(lookup(ws, "org.a.Thing.size").contains("Inherited by"));
        // the JDK has several classes named String, none of which has or inherits such a method
        assertFalse(lookup(ws, "String.valueOf(char[], int, int)").contains("named 'String'"));
    }

    @Test
    void anOverloadInheritedByAnotherClassIsNamed() throws IOException {
        Workspace ws = projectWith(List.of(Map.of(
                "org/a/Thing.java", "package org.a; public class Thing { public void put(String s) {} }",
                "org/b/Thing.java", "package org.b; public class Thing extends org.a.Thing { public void put(int i) {} }",
                "org/c/Thing.java", "package org.c; public class Thing { public void put(int i) {} }")));
        String out = lookup(ws, "Thing.put(String)");
        assertTrue(out.startsWith("Method org.a.Thing.put"), out);
        assertTrue(out.contains("Inherited by 1 other class named 'Thing': org.b.Thing.\n"), out);
    }

    @Test
    void classesNotCheckedForAnInheritedMemberAreCounted() throws IOException {
        Map<String, String> files = gizmoFiles(0, 30, "");
        files.putAll(gizmoFiles(30, 31, "public void build() {}"));
        String out = lookup(projectWith(List.of(files)), "Gizmo.build");
        assertTrue(out.startsWith("Method org.p030.Gizmo.build"), out);
        assertTrue(out.contains("30 other classes named 'Gizmo' do not declare it; whether they inherit it was not checked.\n"), out);
    }

    @Test
    void noneOfAFewClassesHasTheMember() throws IOException {
        String out = lookup(gizmos(25, ""), "Gizmo.build");
        assertTrue(out.startsWith("Classes named 'Gizmo' were found, but none has a member 'build':\n"), out);
        assertTrue(out.contains("... and 15 more\n") && !out.contains("checked"), out);
    }

    // ---- java_explain_error ----

    private static String missingPackages(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) sb.append("App.java:").append(i + 1).append(": error: package p").append(i).append(" does not exist\n");
        return sb.toString();
    }

    @Test
    void errorsThatAreNotExplainedAreCounted() throws IOException {
        Workspace ws = projectWith(List.of());
        String out = explain(ws, missingPackages(11) + missingPackages(11));
        assertTrue(out.startsWith("Explained: the first 8 of 11 different errors. Fix them, build again and pass the new output.\n\n[1] "), out);
        assertTrue(out.contains("[8] ") && !out.contains("[9] "), out);
        assertTrue(explain(ws, missingPackages(8)).startsWith("[1] "));
    }

    @Test
    void callsWithDifferentNumbersOfArgumentsAreDifferentErrors() throws IOException {
        String error = """
                App.java:%d: error: method valueOf in class String cannot be applied to given types;
                  required: Object
                  found:    %s
                """;
        String out = explain(projectWith(List.of()), error.formatted(1, "int,int") + error.formatted(2, "char[],int,int"));
        assertTrue(out.contains("[2] App.java:2"), out);
    }

    @Test
    void longExplanationsEndWithAWholeError() throws IOException {
        StringBuilder errors = new StringBuilder();
        for (String type : List.of("CallableStatement", "PreparedStatement", "ResultSet", "Connection")) {
            errors.append("App.java:").append(errors.length() + 1).append(": error: App is not abstract and does not override abstract method close() in ")
                    .append("java.sql.").append(type).append('\n');
        }
        String out = explain(projectWith(List.of()), errors.toString());
        Matcher m = Pattern.compile("^Explained: the first (\\d) of 4 different errors\\.").matcher(out);
        assertTrue(m.find(), out);
        assertEquals(Long.parseLong(m.group(1)), out.lines().filter(l -> l.matches("\\[\\d] .*")).count(), out);
        assertFalse(out.contains("answer cut"), out);
        assertTrue(out.length() <= Lookup.HARD_LIMIT, "length " + out.length());
    }

    @Test
    void aVeryLongLineOfTheBuildLogDoesNotStopTheAnswer() throws IOException {
        Workspace ws = projectWith(List.of());
        String log = "x".repeat(300_000) + "\n" + ("y".repeat(5_000) + "\n" + "/a.java".repeat(700) + "\n").repeat(200) + missingPackages(1);
        String out = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> explain(ws, log));
        assertTrue(out.startsWith("[1] "), out);
    }

    @Test
    void classesAndJarsNamedInAnExplanationAreCounted() throws IOException {
        List<Map<String, String>> jars = new ArrayList<>();
        for (int i = 0; i < 7; i++) jars.add(Map.of("org/same/C" + i + ".java", "package org.same; public class C" + i + " {}"));
        jars.add(gizmoFiles(0, 11, ""));
        Workspace ws = projectWith(jars);
        String classes = explain(ws, "App.java:3: error: cannot find symbol\n  symbol:   class Gizmo\n  location: class App\n");
        assertTrue(classes.contains("... and 3 more classes named 'Gizmo'\n"), classes);
        // App is in no known build: the advice about the jars is not the point here
        String jarsOfPackage = explain(ws, "App.java:3: error: package org.same does not exist\n");
        assertTrue(jarsOfPackage.contains("... and 2 more jars\n"), jarsOfPackage);
    }

    // ---- java_source ----

    private static final Pattern MORE = Pattern.compile("More: jnav source \"([^\"]+)\" (\\d+) (\\d+)(?: --artifact \"([^\"]+)\")?");

    /** Numbers of the lines shown when every "More" is followed to the end. */
    private static List<Integer> linesFollowingMore(Workspace ws, String name, String artifact) {
        List<Integer> seen = new ArrayList<>();
        String out = source(ws, name, null, null, artifact);
        for (int calls = 0; calls < 60; calls++) {
            assertTrue(out.length() <= Lookup.HARD_LIMIT && !out.contains("answer cut"), out);
            List<Integer> shown = out.lines().map(Pattern.compile("^ *(\\d+)\\| .*")::matcher).filter(Matcher::matches).map(m -> Integer.parseInt(m.group(1))).toList();
            seen.addAll(shown);
            Matcher header = Pattern.compile("Lines (\\d+)-(\\d+) of (\\d+)").matcher(out);
            if (header.find()) {
                assertEquals(shown.get(0), Integer.parseInt(header.group(1)), out);
                assertEquals(shown.get(shown.size() - 1), Integer.parseInt(header.group(2)), out);
            }
            Matcher more = MORE.matcher(out);
            if (!more.find()) return seen;
            out = source(ws, more.group(1), Integer.parseInt(more.group(2)), Integer.parseInt(more.group(3)), more.group(4));
        }
        throw new AssertionError("the hints do not come to an end");
    }

    private static String longLines(int count, int length) {
        return ("// " + "x".repeat(length) + "\n").repeat(count);
    }

    private static List<Integer> oneTo(int last) {
        return IntStream.rangeClosed(1, last).boxed().toList();
    }

    @Test
    void everyLineOfAClassWithLongLinesCanBeReached() throws IOException {
        Workspace ws = projectWith(List.of(Map.of("org/l/Long.java", "package org.l;\npublic class Long {\n" + longLines(500, 200) + "}")));
        assertEquals(oneTo(503), linesFollowingMore(ws, "org.l.Long", null));
        String out = source(ws, "org.l.Long", 1, 400, null);
        assertTrue(out.length() > 15_000 && out.length() <= Lookup.MAX_CHARS + 500, "length " + out.length());
    }

    @Test
    void aLineLongerThanAnAnswerIsShownInPart() throws IOException {
        Workspace ws = projectWith(List.of(Map.of("org/l/Long.java", "package org.l;\npublic class Long {\n" + longLines(1, 50_000) + "int a;\n}")));
        String out = source(ws, "org.l.Long", 3, 5, null);
        assertTrue(out.contains("(line 3 has 50003 characters, only the first "), out.substring(out.length() - 300));
        assertEquals(oneTo(5), linesFollowingMore(ws, "org.l.Long", null));
    }

    @Test
    void aNestedClassShownWholeDoesNotOfferTheRestOfTheFileAsMoreOfIt() throws IOException {
        Workspace ws = projectWith(List.of(Map.of("org/l/Outer.java", "package org.l;\npublic class Outer {\npublic static class In {\nint a;\n}\nint b;\n}")));
        String out = source(ws, "Outer.In", null, null, null);
        assertTrue(out.contains("Lines 3-5 of 7:"), out);
        assertTrue(out.contains("In ends here. The rest of the file: jnav source \"org.l.Outer\"\n"), out);
        assertFalse(out.contains("More:"), out);
    }

    @Test
    void everyLineOfAFileInTwoJarsCanBeReached() throws IOException {
        Workspace ws = projectWith(List.of(
                Map.of("data/table.txt", "first jar\n" + longLines(299, 100).strip()),
                Map.of("data/table.txt", "second jar\n" + longLines(299, 100).strip())));
        String both = source(ws, "data/table.txt", null, null, null);
        assertTrue(both.startsWith("2 files match"), both);
        assertEquals(2, MORE.matcher(both).results().count(), both);
        assertEquals(oneTo(300), linesFollowingMore(ws, "data/table.txt", "org.x:lib1:1.0"));
        String second = source(ws, "data/table.txt", 1, 2, "org.x:lib1:1.0");
        assertTrue(second.contains("second jar") && !second.contains("first jar"), second);
    }

    @Test
    void aRangeAfterTheEndOfAFileShowsItsLastLine() throws IOException {
        Workspace ws = projectWith(List.of(Map.of("data/a.txt", "one\ntwo")));
        String out = source(ws, "data/a.txt", 50, 90, null);
        assertTrue(out.contains("Lines 2-2 of 2"), out);
        assertTrue(out.contains("two"), out);
    }

    @Test
    void severalLongFilesStayWithinTheLimit() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) files.put("data/with/a/rather/long/path/to/the/file/table" + i + ".txt", longLines(100, 100));
        Workspace ws = projectWith(List.of(files));
        String out = source(ws, "data/**", null, null, null);
        assertTrue(out.startsWith("40 files match"), out);
        assertFalse(out.contains("answer cut"), out);
        assertTrue(out.contains("--artifact \"org.x:lib0:1.0\""), out);
        String tool = SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, "data/**", null, null, null, null, Style.MCP);
        assertTrue(tool.contains(", artifact=\"org.x:lib0:1.0\")"), tool);
    }

    @Test
    void aFileWithoutRoomForItsFirstLineIsLeftForAnotherCall() throws IOException {
        Workspace ws = projectWith(List.of(new TreeMap<>(Map.of("d/a.txt", longLines(100, 100), "d/b.txt", longLines(100, 100), "d/c.txt", "z".repeat(5_000)))));
        String out = source(ws, "d/*", null, null, null);
        assertFalse(out.contains("only the first"), out);
        assertTrue(out.contains("- d/c.txt"), out);
        assertTrue(source(ws, "d/c.txt", null, null, null).contains("z".repeat(5_000)));
    }

    @Test
    void theLineBreakAtTheEndOfAFileIsNotALine() throws IOException {
        Workspace ws = projectWith(List.of(Map.of("data/a.txt", "one\ntwo\n")));
        String out = source(ws, "data/a.txt", 2, 9, null);
        assertTrue(out.contains("Lines 2-2 of 2:\n2| two\n"), out);
    }

    @Test
    void aFileWithoutExtensionIsFoundWithItsArtifact() throws IOException {
        Workspace ws = projectWith(List.of(Map.of("LICENSE", "do what you want")));
        assertTrue(source(ws, "LICENSE", null, null, "org.x:lib0:1.0").contains("do what you want"));
        // a class in the same jar whose name differs only in case
        ws = projectWith(List.of(Map.of("LICENSE", "do what you want", "org/x/License.java", "package org.x; public class License {}")));
        assertTrue(source(ws, "LICENSE", null, null, "org.x:lib0:1.0").contains("do what you want"));
        // the artifact does not make a class a file
        assertTrue(source(ws, "org.x.License", null, null, "org.x:lib0:1.0").contains("public class License"));
        assertTrue(source(ws, "java.util.HashMapp", null, null, "lib0").contains("java.util.HashMap  ("));
    }

    @Test
    void allFilesThatMatchAreCounted() throws IOException {
        List<Map<String, String>> jars = new ArrayList<>();
        for (int j = 0; j < 3; j++) {
            Map<String, String> files = new LinkedHashMap<>();
            for (int i = 0; i < 150; i++) files.put("data/f" + i + ".txt", "x");
            jars.add(files);
        }
        String out = source(projectWith(jars), "data/*", null, null, null);
        assertTrue(out.startsWith("450 files match 'data/*'."), out);
        assertTrue(out.contains("... and 417 more\n"), out);
    }

    private static final Pattern NARROWER = Pattern.compile("To see fewer, narrow the search, e\\.g\\. jnav source \"([^\"]+)\" --artifact \"([^\"]+)\"\n");

    private static Map<String, String> files(String... paths) {
        Map<String, String> files = new LinkedHashMap<>();
        for (String p : paths) files.put(p, "x");
        return files;
    }

    private static String[] paths(String pattern, int count) {
        return IntStream.range(0, count).mapToObj(i -> pattern.formatted(i)).toArray(String[]::new);
    }

    /**
     * Follows the advice how to see fewer files until an answer names all it found. Every answer must find fewer files than
     * the one before.
     */
    private static String narrowed(Workspace ws, String name, String artifact) {
        String out = source(ws, name, null, null, artifact);
        for (int calls = 0; calls < 5; calls++) {
            Matcher m = NARROWER.matcher(out);
            if (!m.find()) return out;
            String next = source(ws, m.group(1), null, null, m.group(2));
            assertTrue(matches(next) > 0 && matches(next) < matches(out), m.group() + next);
            out = next;
        }
        throw new AssertionError("still not narrow: " + out);
    }

    private static int matches(String answer) {
        Matcher m = Pattern.compile("^(\\d+) files? match").matcher(answer);
        assertTrue(m.find(), answer);
        return Integer.parseInt(m.group(1));
    }

    @Test
    void filesOfManyJarsAreNarrowedToOneJar() throws IOException {
        List<Map<String, String>> jars = new ArrayList<>();
        for (int i = 0; i < 60; i++) jars.add(files("META-INF/a.txt", "META-INF/b.txt"));
        Workspace ws = projectWith(jars);
        String out = source(ws, "META-INF/*", null, null, null);
        assertTrue(out.contains("\n117 other matches, the first 30 are listed. To see fewer, narrow the search, "
                + "e.g. jnav source \"META-INF/*\" --artifact \"org.x:lib16:1.0\"\n"), out);
        assertTrue(out.contains("... and 87 more\n"), out);
        assertEquals(2, matches(narrowed(ws, "META-INF/*", null)));
        // the caller's own artifact fits all jars
        assertEquals(2, matches(narrowed(ws, "META-INF/?.txt", "org.x")));

        String tool = SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, "META-INF/*", null, null, null, null, Style.MCP);
        assertTrue(tool.contains("e.g. java_source(\"META-INF/*\", artifact=\"org.x:lib16:1.0\")\n"), tool);
    }

    @Test
    void filesOfOneJarAreNarrowedByPath() throws IOException {
        Map<String, String> files = files(paths("conf/a/messages_%03d.properties", 50));
        files.putAll(files(paths("conf/b/messages_%03d.properties", 50)));
        files.putAll(files("root.properties", "conf/top.properties"));
        Workspace ws = projectWith(List.of(files));
        String out = source(ws, "**.properties", null, null, null);
        Matcher m = NARROWER.matcher(out);
        assertTrue(m.find(), out);
        assertTrue(m.group(1).matches("conf/a/messages_0\\d\\*"), out);
        String narrowed = narrowed(ws, "**.properties", null);
        assertTrue(matches(narrowed) <= 30, narrowed);
        // the files next to the first one that was not named
        assertTrue(narrowed.contains("conf/a/messages_033.properties"), narrowed);
        narrowed(ws, "conf/a/*", "lib0");
    }

    @Test
    void jarsWithOneNameAreNarrowedByPath() throws IOException {
        // jars for different platforms, or a version whose number starts like another one
        Path own = Files.createTempDirectory(dir, "test");
        List<Artifact> artifacts = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Path jar = TestBuilds.jar(Files.createDirectories(own.resolve("jar" + i)), "native-" + i, files(paths("lib/f%02d.txt", 40)));
            artifacts.add(TestBuilds.mainDep("org.x:native:1.0" + ".1".repeat(i), jar));
        }
        TestBuilds.build(own.resolve("project"), artifacts.toArray(Artifact[]::new));
        Workspace ws = new Workspace(own.resolve("project"), false);
        String narrowed = narrowed(ws, "lib/*", "org.x:native:1.0");
        assertTrue(matches(narrowed) <= 30, narrowed);
    }

    @Test
    void oneFileInManyJarsWithOneNameHasNoAdvice() throws IOException {
        Path own = Files.createTempDirectory(dir, "test");
        List<Artifact> artifacts = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Path jar = TestBuilds.jar(Files.createDirectories(own.resolve("jar" + i)), "native-" + i, files("LICENSE"));
            artifacts.add(TestBuilds.mainDep("org.x:native:1.0", jar));
        }
        TestBuilds.build(own.resolve("project"), artifacts.toArray(Artifact[]::new));
        String out = source(new Workspace(own.resolve("project"), false), "LICENSE", null, null, "native");
        assertTrue(out.startsWith("40 files match"), out);
        assertFalse(out.contains("To see fewer"), out);
        assertTrue(out.contains("... and 7 more\n"), out);
    }

    @Test
    void aCompleteListOfFilesHasNoAdvice() throws IOException {
        Workspace all = projectWith(List.of(files(paths("data/f%02d.txt", 33))));
        assertFalse(source(all, "data/*", null, null, null).contains("To see fewer"));
        Workspace more = projectWith(List.of(files(paths("data/f%02d.txt", 34))));
        assertTrue(source(more, "data/*", null, null, null).contains("To see fewer"));
    }

    @Test
    void theAdviceIsNotCutOffWithTheListOfFiles() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        for (int i = 0; i < 60; i++) files.put("data/" + "long-name/".repeat(20) + i + ".txt", longLines(200, 90));
        Workspace ws = projectWith(List.of(files));
        String out = source(ws, "data/**", null, null, null);
        String cut = Lookup.answer(out, "results may be incomplete: " + "x".repeat(3_900));
        assertTrue(cut.contains("answer cut"), "the test needs an answer that is cut");
        assertTrue(NARROWER.matcher(cut).find(), cut);
    }

    // ---- any answer ----

    @Test
    void cuttingAnAnswerKeepsTheNoteThatItMayBeIncomplete() {
        String note = "NOTE: results may be incomplete" + " (one more build without its dependencies)".repeat(30);
        String out = Lookup.answer("a line of an answer\n".repeat(2_000), note);
        assertTrue(out.endsWith("\n\n" + note), out.substring(out.length() - 300));
        assertTrue(out.length() <= Lookup.HARD_LIMIT, "length " + out.length());
        Matcher m = Pattern.compile("\\.\\.\\. answer cut: (\\d+) of 40000 characters shown\\.").matcher(out);
        assertTrue(m.find(), out.substring(out.length() - 2_000));
        assertEquals(Integer.parseInt(m.group(1)), out.lastIndexOf("a line of an answer\n") + "a line of an answer\n".length());
        assertEquals("short\n\nNOTE", Lookup.answer("short", "NOTE"));
        assertEquals("short", Lookup.answer("short", null));
    }

    @Test
    void aVeryLongNoteLeavesRoomForTheAnswer() {
        String note = "NOTE: results may be incomplete" + "\n- a build that jnav is not allowed to run".repeat(1_000);
        for (String body : List.of("a short answer", "a line of an answer\n".repeat(2_000))) {
            String out = Lookup.answer(body, note);
            assertTrue(out.length() <= Lookup.HARD_LIMIT, "length " + out.length());
            assertTrue(out.startsWith(body.substring(0, 14)) && out.contains("\n\nNOTE: results may be incomplete\n- a build"), out);
            assertTrue(out.endsWith("to run\n... this note is longer: jnav status names all builds"), out.substring(out.length() - 200));
        }
    }

    @Test
    void theNoteSurvivesInLongAnswersOfTheTools() throws IOException {
        StringBuilder body = new StringBuilder("package org.l;\npublic class Long {\n");
        for (String type : List.of("int", "long", "char")) body.append("public void big(").append(type).append(" a) {\n").append(longLines(200, 90)).append("}\n");
        projectWith(List.of(Map.of("org/l/Long.java", body + "}", "data/a.txt", longLines(300, 100))));
        Path own;
        try (var dirs = Files.list(dir)) {
            own = dirs.findFirst().orElseThrow();
        }
        for (int i = 0; i < 60; i++) TestBuilds.settingsGradle(own.resolve("untrusted" + i), "");
        Workspace ws = new Workspace(own, false);
        for (String out : List.of(lookup(ws, "org.l.Long.big"), source(ws, "org.l.Long", 1, 400, null), source(ws, "data/a.txt", null, null, null),
                explain(ws, missingPackages(300)))) {
            assertTrue(out.contains("results may be incomplete") && out.endsWith("jnav status names all builds"), out);
            assertTrue(out.length() <= Lookup.HARD_LIMIT, "length " + out.length());
        }
    }

    @Test
    void longCodeOfSeveralOverloadsSaysWhereItContinues() throws IOException {
        StringBuilder body = new StringBuilder("package org.l;\npublic class Long {\n");
        for (String type : List.of("int", "long", "char")) {
            body.append("public void big(").append(type).append(" a) {\n").append(longLines(200, 90)).append("}\n");
        }
        Workspace ws = projectWith(List.of(Map.of("org/l/Long.java", body + "}")));
        String out = lookup(ws, "org.l.Long.big");
        assertFalse(out.contains("answer cut"), out);
        Matcher m = Pattern.compile("\\.\\.\\. (\\d+) more lines; continue with jnav source \"org\\.l\\.Long\" (\\d+) (\\d+)").matcher(out);
        assertTrue(m.find(), out);
        assertEquals(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(3)) - Integer.parseInt(m.group(2)) + 1, out);
    }
}
