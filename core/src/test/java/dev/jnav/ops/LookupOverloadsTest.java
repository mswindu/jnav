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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** How answers show methods with many overloads: nothing may look absent, and every hint must lead to what it promises. */
class LookupOverloadsTest {
    /** Overloads are listed, without code, from six on: these five do not fold into each other or into tested ones. */
    private static final String PADDING = """
            public void %1$s(boolean a) {}
            public void %1$s(char a) {}
            public void %1$s(byte a) {}
            public void %1$s(short a) {}
            public void %1$s(float a) {}
            """;
    private static final String LONG_TYPE = "java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<String>>";

    @TempDir
    Path dir;

    @AfterEach
    void closeJars() throws InterruptedException {
        DecompilerAccess.reset();
        ZipsAccess.closeAll();
    }

    /** A project whose only dependency has the class {@code org.o.Many} with this body, and the given other classes. */
    private Workspace projectWith(String body, String... otherClasses) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("org/o/Many.java", "package org.o; public class Many {\n" + body + "}");
        for (String c : otherClasses) {
            Matcher name = Pattern.compile("(?:class|enum) (\\w+)").matcher(c);
            assertTrue(name.find());
            files.put("org/o/" + name.group(1) + ".java", "package org.o; " + c);
        }
        Path own = Files.createTempDirectory(dir, "test");
        Path jar = TestBuilds.jar(Files.createDirectories(own.resolve("repo")), "many-1.0", files);
        Path project = own.resolve("project");
        TestBuilds.build(project, TestBuilds.mainDep("org.o:many:1.0", jar));
        return new Workspace(project, false);
    }

    private static String lookup(Workspace ws, String query) {
        return lookup(ws, query, false);
    }

    private static String lookup(Workspace ws, String query, boolean all) {
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, all, Style.CLI);
    }

    /** Lines of the answer that declare a method or a constructor with this name. */
    private static List<String> lines(String answer, String name) {
        return answer.lines().map(String::strip).filter(l -> l.matches("(public|protected|private|@Deprecated) .*\\b" + name + "\\(.*")).toList();
    }

    /** The query of the hint with which the answer tells how to see all overloads. */
    private static String hintedQuery(String answer, String wanted) {
        Matcher m = Pattern.compile("jnav lookup \"([^\"]*)\"").matcher(answer.substring(answer.indexOf("more overloads of")));
        while (m.find()) if (m.group(1).equals(wanted)) return m.group(1);
        throw new AssertionError("no hint for " + wanted + " in:\n" + answer);
    }

    /** {@code count} overloads that do not fold: the types of the first parameter are all different. */
    private static String different(String declaration, int count) {
        String[] primitives = {"int", "long", "double", "boolean", "char", "byte", "short", "float"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(declaration).append('(').append(primitives[i % 8]).append("[]".repeat(i / 8)).append(" a, ").append(LONG_TYPE).append(" b) {}\n");
        }
        return sb.toString();
    }

    /** {@code pairs} overloads that do not fold into each other, each with a form that lacks the last parameter. */
    private static String pairs(String declaration, int pairs) {
        String longer = different(declaration, pairs);
        return longer + longer.replace(", " + LONG_TYPE + " b", "");
    }

    /** Methods with different names, about 110 characters of the list each. */
    private static String filler(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) sb.append("public void filler").append(i).append('(').append(LONG_TYPE).append(" a) {}\n");
        return sb.toString();
    }

    // ---- forms without the last parameters ----

    @Test
    void formsWithoutTheLastParametersAreOneLine() throws IOException {
        Workspace ws = projectWith("""
                public void f() {}
                public void f(int a) {}
                public void f(int a, String b) {}
                public void f(int a, String b, long c) {}
                public void f(int a, String b, long c, java.util.Map<String, Integer> d) {}
                public void f(int a, String b, long c, java.util.Map<String, Integer> d, int e) {}
                """);
        String out = lookup(ws, "Many.f");
        assertTrue(out.startsWith("Method org.o.Many.f (6 overloads)"), out);
        List<String> f = lines(out, "f");
        assertEquals(1, f.size(), out);
        assertTrue(f.get(0).endsWith(", int)   [also without the last 1 to 5 parameters]"), out);
    }

    @Test
    void missingFormsAreNotPromised() throws IOException {
        Workspace ws = projectWith("""
                public void f(int a) {}
                public void f(int a, int b, int c) {}
                public void f(int a, int b, int c, int d) {}
                public void g(int a) {}
                public void g(int a, int b) {}
                public void h(int a) {}
                public void h(int a, int b, int c) {}
                public void k(int a) {}
                public void k(int a, int b) {}
                public void k(int a, int b, int c, int d) {}
                public void k(int a, int b, int c, int d, int e) {}
                """ + PADDING.formatted("f") + PADDING.formatted("g") + PADDING.formatted("h") + PADDING.formatted("k"));
        String f = lookup(ws, "Many.f");
        assertTrue(f.contains("f(int, int, int, int)   [also without the last 1 or 3 parameters]\n"), f);
        String g = lookup(ws, "Many.g");
        assertTrue(g.contains("g(int, int)   [also without the last parameter]\n"), g);
        String k = lookup(ws, "Many.k");
        assertTrue(k.contains("k(int, int, int, int, int)   [also without the last 1, 3 or 4 parameters]\n"), k);
        String h = lookup(ws, "Many.h");
        assertTrue(h.contains("h(int, int, int)   [also without the last 2 parameters]\n"), h);
    }

    @Test
    void overloadsThatDifferInMoreThanTheLastParametersStayApart() throws IOException {
        Workspace ws = projectWith("""
                public int f(int a) { return 0; }
                public void f(int a, int b) {}
                public void f(long a) throws java.io.IOException {}
                public void f(long a, int b) {}
                @Deprecated public void f(double a) {}
                public void f(double a, int b) {}
                public void f(String a, int b) {}
                public void f(String a, long b, int c) {}
                public static void f(char a) {}
                public void f(char a, int b) {}
                """);
        String out = lookup(ws, "Many.f");
        assertEquals(10, lines(out, "f").size(), out);
        assertFalse(out.contains("also without"), out);
    }

    @Test
    void anInheritedFormIsNotHiddenInAMethodOfTheSubclass() throws IOException {
        Workspace ws = projectWith("public void f(int a) {}",
                "public class Sub extends Many { public void f(int a, int b) {}\n" + PADDING.formatted("f") + "}");
        String out = lookup(ws, "Sub.f");
        assertTrue(out.contains("public void f(int)   [in org.o.Many]\n"), out);
        assertTrue(out.contains("public void f(int, int)\n"), out);
    }

    @Test
    void aFormOfTwoLongerOverloadsIsMentionedOnce() throws IOException {
        Workspace ws = projectWith("""
                public void f(int a) {}
                public void f(int a, int b) {}
                public void f(int a, long b) {}
                """ + PADDING.formatted("f"));
        String out = lookup(ws, "Many.f");
        assertEquals(7, lines(out, "f").size(), out);
        assertEquals(1, lines(out, "f").stream().filter(l -> l.contains("also without")).count(), out);
    }

    @Test
    void aFoldedLineStandsWhereItsFirstFormWas() throws IOException {
        Workspace ws = projectWith("public void f(int a) {}\n" + PADDING.formatted("f") + "public void f(int a, int b) {}\n");
        assertTrue(lines(lookup(ws, "Many.f"), "f").get(0).startsWith("public void f(int, int)"));
    }

    @Test
    void theJavaVersionStaysAtTheEndOfAFoldedLine() throws IOException {
        TestBuilds.buildForJava(dir.resolve("java8"), 8);
        String out = lookup(new Workspace(dir.resolve("java8"), false), "java.util.List.of");
        assertTrue(out.lines().anyMatch(l -> l.contains("   [also without the last 1 to 10 parameters]   // Java 9+: NOT available")), out);
    }

    @Test
    void aFormThatTheTargetJavaLacksIsNotFolded() throws IOException {
        assumeTrue(Runtime.version().feature() >= 21, "String.indexOf(int, int, int) is there since Java 21");
        TestBuilds.buildForJava(dir.resolve("java17"), 17);
        String out = lookup(new Workspace(dir.resolve("java17"), false), "java.lang.String.indexOf");
        List<String> newer = lines(out, "indexOf").stream().filter(l -> l.contains("// Java 21+")).toList();
        assertEquals(2, newer.size(), out);
        for (String l : newer) assertFalse(l.contains("also without"), out);
    }

    // ---- the list of a class ----

    @Test
    void listOfUpTo6000CharactersIsShownAsItIs() throws IOException {
        String body = "public void f(int a) {}\npublic void f(int a, int b) {}\n" + filler(35) + "public void x%s() {}\n";
        String out = lookup(projectWith(body.formatted("")), "Many");
        int list = out.indexOf("(public and protected") - out.indexOf("Constructors:");
        String atTheLimit = lookup(projectWith(body.formatted("x".repeat(6_000 - list))), "Many");
        assertEquals(2, lines(atTheLimit, "f").size(), atTheLimit);
        assertFalse(atTheLimit.contains("also without"), atTheLimit);
        String overTheLimit = lookup(projectWith(body.formatted("x".repeat(6_001 - list))), "Many");
        assertEquals(1, lines(overTheLimit, "f").size(), overTheLimit);
    }

    @Test
    void longListFoldsFormsWithoutTheLastParameters() throws IOException {
        Workspace ws = projectWith("public void f(int a) {}\npublic void f(int a, int b) {}\n" + filler(60));
        String out = lookup(ws, "Many");
        assertEquals(List.of("public void f(int, int)   [also without the last parameter]"), lines(out, "f"), out);
        assertTrue(out.contains("Methods (62):"), out);
        assertFalse(out.contains("more overloads"), out);
    }

    /** {@code EgressServiceClient} of LiveKit: Kotlin compiles default parameter values to 40 overloads of one method. */
    @Test
    void defaultParametersOfKotlinDoNotPushOtherMethodsOut() throws IOException {
        StringBuilder body = new StringBuilder();
        for (String name : List.of("start", "record")) {
            for (int params = 9; params >= 2; params--) {
                for (String output : List.of("int", "long", "char", "byte", "short")) {
                    body.append("public void ").append(name).append("(String room, ").append(output).append(" output");
                    for (int p = 2; p < params; p++) body.append(", ").append(LONG_TYPE).append(" p").append(p);
                    body.append(") {}\n");
                }
            }
        }
        Workspace ws = projectWith(body + "public void stop(String id) {}\n");
        assertTrue(body.length() > Lookup.MAX_CHARS, "the test needs a list that would be cut");
        String out = lookup(ws, "Many");
        assertEquals(5, lines(out, "start").size(), out);
        for (String l : lines(out, "start")) assertTrue(l.endsWith("[also without the last 1 to 7 parameters]"), l);
        assertEquals(1, lines(out, "stop").size(), out);
        assertFalse(out.contains("not shown") || out.contains("more overloads"), out);
    }

    @Test
    void differentOverloadsAreCountedWhenTheListWouldBeCut() throws IOException {
        Workspace ws = projectWith(different("public void convert", 60) + "private void convert(java.util.Locale l) {}\n" + filler(70));
        String out = lookup(ws, "Many");
        assertEquals(3, lines(out, "convert").size(), out);
        assertTrue(out.contains("... 57 more overloads of convert\n"), out);
        assertEquals(1, lines(out, "filler69").size(), out);
        assertFalse(out.contains("not shown"), out);
        assertTrue(lookup(ws, "Many", true).contains("... 58 more overloads of convert\n"));

        String all = lookup(ws, hintedQuery(out, "org.o.Many.convert"));
        assertEquals(61, lines(all, "convert").size(), all);
    }

    @Test
    void foldedFormsAreCountedAmongTheOverloadsNotShown() throws IOException {
        Workspace ws = projectWith(pairs("public void convert", 60) + filler(70));
        String out = lookup(ws, "Many");
        assertEquals(3, lines(out, "convert").size(), out);
        assertTrue(out.contains("... 114 more overloads of convert\n"), out);
        String all = lookup(ws, hintedQuery(out, "org.o.Many.convert"));
        assertEquals(60, lines(all, "convert").stream().filter(l -> l.endsWith("[also without the last parameter]")).count(), all);
        assertFalse(all.contains("more"), all);
    }

    @Test
    void differentOverloadsAreAllShownWhenTheyFit() throws IOException {
        Workspace ws = projectWith(different("public void convert", 30) + filler(40));
        String out = lookup(ws, "Many");
        assertEquals(30, lines(out, "convert").size(), out);
    }

    @Test
    void constructorsHaveTheirOwnHint() throws IOException {
        Workspace ws = projectWith(different("public Many", 50) + different("public void convert", 50) + filler(60));
        String out = lookup(ws, "Many");
        assertTrue(out.contains("... 47 more overloads of Many\n"), out);
        assertTrue(out.contains("... 47 more overloads of convert\n"), out);
        hintedQuery(out, "org.o.Many.convert");
        String all = lookup(ws, hintedQuery(out, "new org.o.Many"));
        assertEquals(50, lines(all, "Many").size(), all);
    }

    @Test
    void inheritedOverloadsAreCountedToo() throws IOException {
        Workspace ws = projectWith(different("public void convert", 60) + filler(90), "public class Child extends Many {}");
        String out = lookup(ws, "Child");
        assertTrue(out.contains("... 57 more overloads of convert\n"), out);
        String all = lookup(ws, hintedQuery(out, "org.o.Child.convert"));
        assertEquals(60, lines(all, "convert").size(), all);
    }

    @Test
    void aListThatIsStillTooLongNamesTheMethodsItLeavesOut() throws IOException {
        Workspace ws = projectWith(different("public void convert", 60) + filler(400));
        String out = lookup(ws, "Many");
        assertTrue(lines(out, "filler399").isEmpty(), out);
        for (int i = 0; i < 400; i++) {
            assertTrue(Pattern.compile("\\bfiller" + i + "\\b").matcher(out).find(), "filler" + i + " in:\n" + out);
        }
        hintedQuery(out, "org.o.Many.convert");
        assertTrue(out.length() <= Lookup.MAX_CHARS, "room for the note about incomplete results: " + out.length());
    }

    @Test
    void aNameCutInTheMiddleOfItsOverloadsIsNamed() throws IOException {
        Workspace ws = projectWith(filler(78) + "public void last(int a) {}\npublic void last(" + wide(8) + ") {}\n");
        String out = lookup(ws, "Many");
        assertEquals(1, lines(out, "last").size(), out);
        assertTrue(out.lines().anyMatch(l -> l.startsWith("Methods in the lines not shown (1 name): last")), out);
    }

    @Test
    void namesThatDoNotFitAreCounted() throws IOException {
        Workspace ws = projectWith(filler(700).replace("filler", "aVeryLongNameOfAMethodThatFillsTheAnswer"));
        String out = lookup(ws, "Many");
        Matcher m = Pattern.compile("Methods in the lines not shown \\((\\d+) names\\): (.*), and (\\d+) more").matcher(out);
        assertTrue(m.find(), out);
        int notShown = Integer.parseInt(m.group(1));
        assertEquals(700, notShown + out.lines().filter(l -> l.startsWith("  public void ")).count(), out);
        assertEquals(notShown, m.group(2).split(", ").length + Integer.parseInt(m.group(3)), out);
        assertTrue(out.length() <= Lookup.MAX_CHARS, "length " + out.length());
    }

    /** Fields of one line each, about 50 characters of the list. */
    private static String constants(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) sb.append("public static final int LIMIT").append(i).append("X = ").append(i).append(";\n");
        return sb.toString();
    }

    /** The query of the hint how to see a member that the list leaves out. */
    private static String exampleOfHidden(String answer) {
        Matcher m = Pattern.compile("Look up one directly, e\\.g\\. jnav lookup \"([^\"]+)\"").matcher(answer);
        assertTrue(m.find(), answer);
        return m.group(1);
    }

    @Test
    void aListOfUpTo10000CharactersIsNotCut() throws IOException {
        String body = filler(80) + "public void x%s() {}\n";
        String out = lookup(projectWith(body.formatted("")), "Many");
        int list = out.indexOf("(public and protected") - out.indexOf("Constructors:");
        assertTrue(list < 10_000, "length " + list);
        String atTheLimit = lookup(projectWith(body.formatted("x".repeat(10_000 - list))), "Many");
        assertFalse(atTheLimit.contains("not shown"), atTheLimit);
        String overTheLimit = lookup(projectWith(body.formatted("x".repeat(10_001 - list))), "Many");
        assertTrue(overTheLimit.contains("more members not shown"), overTheLimit);
        assertTrue(overTheLimit.length() < 11_000, "length " + overTheLimit.length());
        for (int i = 0; i < 80; i++) assertTrue(overTheLimit.contains("filler" + i), "filler" + i + " in:\n" + overTheLimit);
    }

    @Test
    void constantsDoNotPushMethodsOut() throws IOException {
        Workspace ws = projectWith(constants(200) + filler(60));
        String out = lookup(ws, "Many");
        for (int i = 0; i < 60; i++) assertEquals(1, lines(out, "filler" + i).size(), "filler" + i + " in:\n" + out);
        assertFalse(out.contains("Methods in the lines not shown"), out);
        assertTrue(out.indexOf("Fields:") > out.indexOf("filler59("), out);
        Matcher m = Pattern.compile("Fields in the lines not shown \\((\\d+) names\\): (.*)").matcher(out);
        assertTrue(m.find(), out);
        int shown = (int) out.lines().filter(l -> l.startsWith("  public static final int LIMIT")).count();
        assertTrue(shown > 0, out);
        assertEquals(200, shown + Integer.parseInt(m.group(1)), out);
        for (int i = 0; i < 200; i++) assertTrue(out.contains("LIMIT" + i + "X"), "LIMIT" + i + " in:\n" + out);
        assertTrue(lookup(ws, exampleOfHidden(out)).startsWith("Field org.o.Many.LIMIT" + shown + "X\n"), out);
        assertTrue(out.length() < 11_000, "length " + out.length());
    }

    @Test
    void fieldsStayBeforeMethodsInACompleteList() throws IOException {
        String out = lookup(projectWith(constants(20) + filler(60)), "Many");
        assertTrue(out.indexOf("Fields:") < out.indexOf("Methods ("), out);
        assertFalse(out.contains("not shown"), out);
    }

    @Test
    void fieldsDoNotCostMethodsTheirOverloads() throws IOException {
        String out = lookup(projectWith(constants(200) + different("public void convert", 20) + filler(20)), "Many");
        assertEquals(20, lines(out, "convert").size(), out);
        assertTrue(out.contains("Fields in the lines not shown"), out);
    }

    @Test
    void aLongListOfMethodsAndAnotherOfFieldsShareTheLimit() throws IOException {
        Workspace ws = projectWith(constants(400) + filler(300));
        String out = lookup(ws, "Many");
        assertTrue(lines(out, "filler30").size() == 1, out);
        for (int i = 0; i < 300; i++) assertTrue(Pattern.compile("\\bfiller" + i + "\\b").matcher(out).find(), "filler" + i + " in:\n" + out);
        Matcher m = Pattern.compile("Fields in the lines not shown \\(400 names\\): (.*), and (\\d+) more").matcher(out);
        assertTrue(m.find(), out);
        assertEquals(400, m.group(1).split(", ").length + Integer.parseInt(m.group(2)), out);
        assertFalse(out.contains("Fields:\n"), "a title without fields in:\n" + out);
        assertTrue(out.length() < 12_000, "length " + out.length());
    }

    @Test
    void nestedTypesAndMethodsShareTheLimit() throws IOException {
        StringBuilder nested = new StringBuilder();
        for (int i = 0; i < 300; i++) nested.append("public static class Nested").append(i).append(" {}\n");
        String out = lookup(projectWith(nested + filler(200)), "Many");
        Matcher m = Pattern.compile("Nested types: (.*), and (\\d+) more\n").matcher(out);
        assertTrue(m.find(), out);
        assertTrue(m.group(1).length() > 3_000, out);
        assertEquals(300, m.group(1).split(", ").length + Integer.parseInt(m.group(2)), out);
        assertEquals(1, lines(out, "filler9").size(), out);
        for (int i = 0; i < 200; i++) assertTrue(Pattern.compile("\\bfiller" + i + "\\b").matcher(out).find(), "filler" + i + " in:\n" + out);
        assertTrue(out.length() < 11_000, "length " + out.length());
    }

    @Test
    void theExampleOfAHiddenMemberOpensIt() throws IOException {
        String method = exampleOfHidden(lookup(projectWith(filler(120)), "Many"));
        assertTrue(method.matches("org\\.o\\.Many\\.filler\\d+"), method);

        Workspace child = projectWith(filler(120), "public class Child extends Many {}");
        String inherited = exampleOfHidden(lookup(child, "Child"));
        assertTrue(inherited.startsWith("org.o.Child.filler"), inherited);
        assertTrue(lookup(child, inherited).startsWith("Method org.o.Many.filler"), inherited);

        // size() hides the field size, and "Many.Key" would be the nested class
        String wide = ("java.util.Map<" + LONG_TYPE + ", ").repeat(10) + "String" + ">".repeat(10);
        Workspace ws = projectWith(filler(80) + """
                public int size() { return 0; }
                public static class Key {}
                public %s size;
                public Key Key;
                """.formatted(wide));
        String out = lookup(ws, "Many");
        assertEquals(1, lines(out, "filler79").size(), out);
        assertTrue(out.contains("Fields in the lines not shown (2 names): size, Key\n"), out);
        assertFalse(out.contains("Fields:\n"), "a title without fields in:\n" + out);
        assertTrue(lookup(ws, exampleOfHidden(out)).startsWith("Field org.o.Many.Key\n"), out);
    }

    @Test
    void theExampleOfAHiddenConstructorIsTheConstructor() throws IOException {
        StringBuilder constructors = new StringBuilder();
        for (String first : List.of("int", "char", "byte", "short", "float")) {
            constructors.append("public Many(").append(first).append(" first, ").append(wide(8)).append(") {}\n");
        }
        Workspace ws = projectWith(constructors + filler(600));
        String out = lookup(ws, "Many");
        assertTrue(out.contains(" names): Many, filler0, "), out);
        assertTrue(lookup(ws, exampleOfHidden(out)).startsWith("Constructors of org.o.Many"), out);
    }

    // ---- lines with very many parameters ----

    /** Parameters of a method: a long and {@code count} of about 110 characters each. */
    private static String wide(int count) {
        StringBuilder sb = new StringBuilder("long p");
        for (int i = 0; i < count; i++) sb.append(", ").append(LONG_TYPE).append(" p").append(i);
        return sb.toString();
    }

    /** {@code Message} of telegrambots: a constructor with 126 parameters left no room for any of its 328 methods. */
    @Test
    void aVeryLongLineDoesNotEndTheList() throws IOException {
        Workspace ws = projectWith("public Many() {}\npublic Many(" + wide(105) + ") {}\n" + filler(30));
        String out = lookup(ws, "Many");
        for (int i = 0; i < 30; i++) assertEquals(1, lines(out, "filler" + i).size(), "filler" + i + " in:\n" + out);
        assertFalse(out.contains("not shown"), out);
        assertTrue(out.contains("  public Many()\n"), out);
        Matcher m = Pattern.compile("  public Many\\((long.*), \\.\\.\\. (\\d+) more parameters\\)\n").matcher(out);
        assertTrue(m.find(), out);
        int shown = 1 + m.group(1).split("ConcurrentHashMap<", -1).length - 1;
        assertEquals(106, shown + Integer.parseInt(m.group(2)), out);

        Matcher hint = Pattern.compile("All constructors: jnav lookup \"([^\"]+)\"").matcher(out);
        assertTrue(hint.find(), out);
        String all = lookup(ws, hint.group(1));
        assertEquals(106, 1 + all.split("ConcurrentHashMap<", -1).length - 1, all);
    }

    @Test
    void aVeryLongLineIsWholeInAListThatFits() throws IOException {
        String out = lookup(projectWith("public void f(" + wide(40) + ") {}\n" + filler(30)), "Many");
        assertFalse(out.contains("more parameters"), out);
    }

    @Test
    void aMethodWithVeryManyParametersIsShortenedInALongListToo() throws IOException {
        Workspace ws = projectWith("public void f(int a) throws java.io.IOException {}\npublic void f(" + wide(40) + ") throws java.io.IOException {}\n" + filler(400));
        String out = lookup(ws, "Many");
        assertTrue(lines(out, "f").get(1).endsWith(" more parameters) throws java.io.IOException"), out);
        assertTrue(out.contains("All overloads and parameters of a method, e.g. jnav lookup \"org.o.Many.f\"\n"), out);
        assertEquals(1, lines(out, "filler20").size(), out);
    }

    /** {@code name()}, {@code name(p0)} and so on up to {@code name(p0, ..., p39)}: default parameter values of Kotlin. */
    private static String defaultParameters(String name) {
        StringBuilder sb = new StringBuilder();
        for (int params = 40; params >= 0; params--) {
            String all = "long p" + ", " + wide(params);
            sb.append("public void ").append(name).append('(').append(params == 0 ? "" : all.substring(all.indexOf("java."))).append(") {}\n");
        }
        return sb.toString();
    }

    @Test
    void longFormsFoldIntoALongerOne() throws IOException {
        Workspace ws = projectWith(defaultParameters("f") + filler(200));
        String all = lookup(ws, "Many.f");
        assertTrue(all.startsWith("Method org.o.Many.f (41 overloads)"), all);
        List<String> f = lines(all, "f");
        assertEquals(2, f.size(), all);
        assertEquals(41, f.stream().mapToInt(l -> {
            Matcher m = Pattern.compile("also without the last 1 to (\\d+) parameters").matcher(l);
            return m.find() ? 1 + Integer.parseInt(m.group(1)) : 1;
        }).sum(), all);
        String shortened = lines(lookup(ws, "Many"), "f").stream().filter(l -> l.contains(" more parameters)")).findFirst().orElseThrow();
        assertTrue(shortened.contains(" more parameters)   [also without the last 1 to "), shortened);
    }

    @Test
    void severalLongConstructorsHaveOneHint() throws IOException {
        String body = "public Many(int a, " + wide(40) + ") {}\npublic Many(char a, " + wide(40) + ") {}\npublic Many(byte a, " + wide(40) + ") {}\n";
        String out = lookup(projectWith(body + filler(30)), "Many");
        assertEquals(3, lines(out, "Many").stream().filter(l -> l.endsWith(" more parameters)")).count(), out);
        assertEquals(1, out.lines().filter(l -> l.startsWith("All constructors: ")).count(), out);
    }

    @Test
    void aVeryLongLineDoesNotPushFieldsOut() throws IOException {
        String out = lookup(projectWith("public Many(" + wide(80) + ") {}\n" + constants(60) + filler(10)), "Many");
        assertTrue(out.contains(" more parameters)"), out);
        assertEquals(60, out.lines().filter(l -> l.startsWith("  public static final int LIMIT")).count(), out);
        assertFalse(out.contains("not shown"), out);
    }

    @Test
    void aSingleVeryLongParameterIsCounted() throws IOException {
        String type = ("java.util.Map<" + LONG_TYPE + ", ").repeat(12) + "String" + ">".repeat(12);
        String out = lookup(projectWith("public void f(" + type + " a) {}\npublic void g(" + type + " a, " + type + " b) {}\n" + filler(100)), "Many");
        assertTrue(out.contains("  public void f(... 1 parameter)\n"), out);
        assertTrue(out.contains("  public void g(... 2 parameters)\n"), out);
    }

    @Test
    void shortFormsDoNotHideInAVeryLongLine() throws IOException {
        Workspace ws = projectWith("public void f() {}\npublic void f(long a) {}\npublic void f(" + wide(40) + ") {}\n" + PADDING.formatted("f"));
        String out = lookup(ws, "Many.f");
        assertTrue(out.contains("  public void f(long)   [also without the last parameter]\n"), out);
        assertEquals(7, lines(out, "f").size(), out);
        assertFalse(out.contains("more parameters"), out);
    }

    @Test
    void theOverloadsOfOneMethodAreNotLimitedLikeTheListOfAClass() throws IOException {
        String out = lookup(projectWith(different("public void convert", 110)), "Many.convert");
        assertEquals(110, lines(out, "convert").size(), out);
        assertTrue(out.length() > 10_000, "length " + out.length());
    }

    @Test
    void enumConstructorsAreNotListed() throws IOException {
        Workspace ws = projectWith("", "public enum Level { LOW(1); Level(int n) {}\n" + filler(60) + "}");
        String out = lookup(ws, "org.o.Level", true);
        assertTrue(out.contains("Methods ("), out);
        assertFalse(out.contains("Constructors"), out);
    }

    @Test
    void nextStepNamesAMethodWhoseCodeIsShown() throws IOException {
        // five listed overloads of some(), but its lookup also counts the private one
        Workspace ws = projectWith(different("public void convert", 20) + different("public void some", 5) + "private void some() {}\n" + filler(30));
        String out = lookup(ws, "Many");
        assertTrue(out.contains("Next: jnav lookup \"org.o.Many.filler0\" shows the code of a member."), out);
    }

    @Test
    void nextStepGivesParameterTypesWhenEveryMethodHasManyOverloads() throws IOException {
        Workspace ws = projectWith(different("public void convert", 30));
        String out = lookup(ws, "Many");
        assertTrue(out.contains("Next: jnav lookup \"org.o.Many.convert(int, ConcurrentHashMap)\" shows the code of a member."), out);
    }

    // ---- the overloads of one method ----

    @Test
    void otherOverloadsAreLimitedAndSayHowToSeeAll() throws IOException {
        Workspace ws = projectWith(different("public void convert", 30));
        String out = lookup(ws, "Many.convert(int, ConcurrentHashMap)");
        String others = out.substring(out.indexOf("Other overloads:"));
        assertEquals(15, lines(others, "convert").size(), out);
        assertTrue(others.contains("... and 14 more, all in jnav lookup \"org.o.Many.convert\"\n"), out);

        ws = projectWith(pairs("public void convert", 20));
        out = lookup(ws, "Many.convert(int, ConcurrentHashMap)");
        // 39 others: 19 pairs, of which 15 are shown, and then convert(int)
        assertTrue(out.contains("... and 9 more, all in"), out);
    }

    @Test
    void overloadsOverTheLimitAreCounted() throws IOException {
        String wide = different("public void convert", 60).replace(" b)", " b, " + LONG_TYPE + " c, " + LONG_TYPE + " d, " + LONG_TYPE + " e)");
        String out = lookup(projectWith(wide), "Many.convert");
        int shown = lines(out, "convert").size();
        assertTrue(shown > 15 && shown < 60, out);
        assertTrue(out.contains("... and " + (60 - shown) + " more: give the parameter types to see one, or read jnav source \"org.o.Many\"\n"), out);
        assertFalse(out.contains("answer cut"), out);
    }

    @Test
    void hintsForAgentsAreToolCalls() throws IOException {
        Workspace ws = projectWith(different("public void convert", 60) + filler(90));
        String out = Lookup.run(ws.index(Duration.ofSeconds(10)), ws, "Many", false, Style.MCP);
        assertTrue(out.contains("All overloads and parameters of a method, e.g. java_lookup(\"org.o.Many.convert\")\n"), out);
        assertFalse(out.contains("jnav lookup"), out);
    }

    // ---- methods named like a constructor ----

    @Test
    void aMethodNamedInitIsNotAConstructor() throws IOException {
        Workspace ws = projectWith("public Many(String s) {}\npublic void init(int a) {}\npublic void constructor(int a) {}\n",
                "public class Sub extends Many { public Sub() { super(null); } }", "public class Plain { public Plain(int size) {} }");
        assertTrue(lookup(ws, "org.o.Many.init").startsWith("Method org.o.Many.init"));
        assertTrue(lookup(ws, "org.o.Many.init(int)").startsWith("Method org.o.Many.init"));
        assertTrue(lookup(ws, "org.o.Many#constructor").startsWith("Method org.o.Many.constructor"));
        assertTrue(lookup(ws, "org.o.Sub.init").startsWith("Method org.o.Many.init"));
        Workspace two = projectWith("public static class Entry { public Entry(int a) {} }", "public class Other { public static class Entry { public void init() {} public Entry(int a) {} } }",
                "public class Third { public static class Entry { public Entry(int a) {} } }");
        assertTrue(lookup(two, "Entry.init").startsWith("Method org.o.Other.Entry.init"));
        String constructors = lookup(projectWith("public static class Node { public Node(int a) {} }",
                "public class Other { public static class Node { public Node(int a) {} } }"), "Node.init");
        assertTrue(constructors.startsWith("Several classes named 'Node' have a member 'constructor'"), constructors);
        assertTrue(constructors.contains("-> jnav lookup \"new org.o.Other.Node\"\n"), constructors);
        for (String q : List.of("org.o.Plain.init", "org.o.Plain.constructor", "org.o.Plain.<init>", "org.o.Plain#new")) {
            assertTrue(lookup(ws, q).startsWith("Constructor of org.o.Plain"), q);
        }
    }
}
