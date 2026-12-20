package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ZipsAccess;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What is suggested for a member that does not exist: agents invent {@code readJson} for {@code readValue}. */
class SimilarMembersTest {
    @TempDir
    static Path base;
    private static Workspace ws;
    private static ClassIndex ix;

    @BeforeAll
    static void library() throws IOException {
        StringBuilder settings = new StringBuilder();
        for (int i = 10; i < 60; i++) settings.append("    public void tuning").append(i).append("() {}\n");
        Path jar = TestBuilds.jar(Files.createDirectories(base.resolve("repo")), "json-1.0", Map.of(
                "org/json/Tree.java", "package org.json; public class Tree {}",
                "org/json/Addon.java", "package org.json; public class Addon {}",
                "org/json/TimeAddon.java", "package org.json; public class TimeAddon extends Addon {}",
                "org/json/DocMapper.java", """
                        package org.json;
                        public class DocMapper {
                            public static final int MAX_DEPTH = 5;
                            protected Object jsonSource;
                            public <T> T readValue(java.io.File src, Class<T> type) { return null; }
                            public <T> T readValue(byte[] src, Class<T> type) { return null; }
                            public <T> T readValue(String content, Class<T> type) { return null; }
                            public <T> T readValue(String content, Tree type) { return null; }
                            public Tree readTree(String content) { return null; }
                            public Tree reader() { return null; }
                            public <T> T convert(Object from, Class<T> type) { return null; }
                            public String writeValueAsString(Object value) { return null; }
                            public void register(Addon addon) {}
                            public void resize(long size, String... names) {}
                            protected void _readAndClose() {}
                        %s}""".formatted(settings),
                "org/json/FastDocMapper.java", "package org.json; public class FastDocMapper extends DocMapper { public void flush() {}\n"
                        + "    public Tree readTree(String content) { return null; } }",
                "org/json/Dates.java", """
                        package org.json;
                        public interface Dates {
                            Dates plusDays(long days);
                            Dates subtract(Dates other);
                            Dates min(Dates other);
                            Dates minusDays(long days);
                            void each(java.util.function.Consumer<String> action);
                            void walk(String from, java.util.function.Consumer<String> action);
                            void put(String key, Object value);
                            int hashCode();
                            static Dates ofDays(long days) { return null; }
                        }""",
                "org/json/Numbers.java", """
                        package org.json;
                        public class Numbers {
                            public static int[] concat(int[]... parts) { return null; }
                            public static int largest(int first, int... others) { return 0; }
                            public int length() { return 0; }
                            public int max() { return 0; }
                            public String getFileName() { return null; }
                            public Object getFirst() { return null; }
                            public Object removeFirst() { return null; }
                            @Deprecated public void addItem(String item) {}
                            public void putItems(Iterable<String> items) {}
                            protected void loadPart(String name, boolean resolve) {}
                            public void loadPart(String name) {}
                            public void later(java.util.function.Supplier<String> s, java.util.concurrent.Executor e) {}
                            public void then(java.util.function.BiFunction<String, String, String> f, java.util.concurrent.Executor e) {}
                        }""",
                "org/json/MyDates.java", "package org.json; public abstract class MyDates implements Dates {}"));
        Path app = base.resolve("app");
        TestBuilds.build(app, TestBuilds.mainDep("org.json:json:1.0", jar));
        ws = new Workspace(app, false);
        ix = ws.index(Duration.ofSeconds(10));
    }

    @AfterAll
    static void closeJars() {
        ZipsAccess.closeAll();
    }

    /** Maven's output for a call of a missing method; {@code call}: name and argument types. */
    private static String explain(String type, String call) {
        return ExplainError.run(ix, ws, """
                [ERROR] /w/App.java:[20,13] cannot find symbol
                  symbol:   method %s
                  location: class %s
                """.formatted(call, type), Style.CLI);
    }

    private static String lookup(String query) {
        return Lookup.run(ix, ws, query, false, Style.CLI);
    }

    /** The lines below the heading, without indentation. */
    private static List<String> below(String heading, String out) {
        List<String> lines = new ArrayList<>();
        boolean in = false;
        for (String l : out.lines().toList()) {
            if (l.strip().equals(heading)) in = true;
            else if (in && !l.matches("\\s+.*\\(.*")) break;
            else if (in) lines.add(l.strip());
        }
        return lines;
    }

    private static List<String> similar(String out) {
        return below("Similar members:", out).stream().map(l -> l.replaceFirst("\\(.*", "").replaceFirst(".* ", "")).distinct().toList();
    }

    private static final String BY_ARGUMENTS = "Methods that accept these arguments:";

    @Test
    void aSharedWordIsSimilar() {
        List<String> names = similar(lookup("DocMapper.readJson"));
        assertTrue(names.containsAll(List.of("readValue", "readTree")), names.toString());
        assertFalse(names.contains("writeValueAsString"), names.toString());
        assertFalse(lookup("DocMapper.readJson").contains("jsonSource"), "a protected field");
    }

    @Test
    void argumentTypesOrderTheNamesAndTheirOverloads() {
        for (String out : List.of(explain("org.json.DocMapper", "readJson(java.lang.String,java.lang.Class<com.app.Order>)"),
                explain("DocMapper", "readJson(String,Class<Order>)"), lookup("DocMapper.readJson(String, Class)"))) {
            assertEquals("<T> T readValue(String, Class<T>)   [3 more overloads]",
                    below("Similar members:", out).get(0).replaceFirst("^public ", ""), out);
        }
        assertEquals("readTree", similar(explain("org.json.DocMapper", "readJson(java.lang.String)")).get(0));
    }

    @Test
    void anotherWordForTheSameIsSimilar() {
        assertEquals(List.of("readValue", "readTree"), similar(explain("org.json.DocMapper", "deserialize(java.lang.String,java.lang.Class<X>)")));
        assertEquals("plusDays", similar(lookup("Dates.addDays")).get(0));
    }

    /** A hint that does the opposite is worse than none. */
    @Test
    void theOppositeIsNotSuggestedBeforeTheRightOne() {
        assertEquals("minusDays", similar(lookup("Dates.subtractDays")).get(0));
        assertFalse(similar(lookup("DocMapper.writeJson")).contains("readValue"));
    }

    @Test
    void aMisspelledNameComesFirst() {
        assertEquals("readValue", similar(lookup("DocMapper.readValeu")).get(0));
        assertEquals("register", similar(lookup("DocMapper.registr")).get(0));
        // two letters of five are no typo
        assertEquals(List.of("minusDays", "subtract"), similar(lookup("Dates.minus")));
    }

    @Test
    void shortWordsInsideOtherWordsAreNotSimilar() {
        assertFalse(lookup("Dates.has").contains("hashCode("), lookup("Dates.has"));
    }

    @Test
    void withoutASimilarNameTheMethodsForTheArgumentsAreNamedAsSuch() {
        String out = explain("org.json.DocMapper", "fromJson(java.lang.String,java.lang.Class<com.app.Order>)");
        assertFalse(out.contains("Similar members:"), out);
        assertTrue(below(BY_ARGUMENTS, out).get(0).contains("readValue(String, Class<T>)"), out);
    }

    @Test
    void argumentsAreMatchedAsTheCompilerDoes() {
        // a subclass, a widened int with variable arguments, a lambda
        assertTrue(below(BY_ARGUMENTS, explain("org.json.DocMapper", "enable(org.json.TimeAddon)")).get(0).contains("register("));
        assertTrue(below(BY_ARGUMENTS, explain("org.json.DocMapper", "limit(int,java.lang.String,java.lang.String)")).get(0).contains("resize("));
        assertTrue(below(BY_ARGUMENTS, explain("org.json.Dates", "visit(java.lang.String,(x)->x.trim())")).get(0).contains("walk("));
        // anything goes into Object: that says nothing
        assertFalse(explain("org.json.DocMapper", "encrypt(com.app.Order)").contains(BY_ARGUMENTS));
        assertFalse(explain("org.json.DocMapper", "encrypt(<null>)").contains(BY_ARGUMENTS));
    }

    @Test
    void withoutAnythingSimilarTheListOfNamesIsLimited() {
        String out = lookup("DocMapper.encrypt");
        assertFalse(out.contains("Similar members:"), out);
        assertTrue(out.contains("Its methods: readValue, readTree, reader, convert, "), out);
        assertTrue(out.contains(", ... and 17 more\n"), out); // 7 + 50 public names, 40 shown
        assertFalse(out.contains("_readAndClose"), out);
        assertTrue(out.contains("Full list: jnav lookup \"org.json.DocMapper\""), out);
    }

    @Test
    void inheritedMembersAreSuggestedOnceAndSayWhereTheyAre() {
        String out = lookup("FastDocMapper.readJson");
        assertTrue(out.contains("readValue(java.io.File, Class<T>)   [in org.json.DocMapper]"), out);
        assertEquals(1, below("Similar members:", out).stream().filter(l -> l.contains("readTree(")).count(), out);
        assertTrue(lookup("FastDocMapper.encrypt").contains("Its methods: flush, readTree, readValue, "), lookup("FastDocMapper.encrypt"));
    }

    @Test
    void staticMethodsOfAnInterfaceAreNotSuggestedForItsImplementations() {
        assertTrue(similar(lookup("Dates.fromDays")).contains("ofDays"));
        assertFalse(similar(lookup("MyDates.fromDays")).contains("ofDays"));
    }

    @Test
    void constantsAreFoundByTheirWords() {
        assertTrue(lookup("DocMapper.DEPTH").contains("int MAX_DEPTH = 5"), lookup("DocMapper.DEPTH"));
    }

    @Test
    void methodsThatAcceptTheArgumentsComeBeforeNamesThatDoNot() {
        String out = explain("org.json.DocMapper", "treeOf(org.json.TimeAddon)");
        assertTrue(out.indexOf("register(") < out.indexOf("readTree("), out);
        assertTrue(out.indexOf(BY_ARGUMENTS) < out.indexOf("Similar members:"), out);
    }

    @Test
    void wordsThatOnlyJoinOthersAreNotEnough() {
        assertFalse(lookup("Dates.toWeeks").contains("Similar members:"), lookup("Dates.toWeeks"));
        assertFalse(similar(lookup("Dates.ofWeeks")).contains("plusDays"));
    }

    @Test
    void variableArgumentsAreArraysOrSingleValues() {
        assertFalse(explain("org.json.Numbers", "glue(int,int)").contains("concat("), explain("org.json.Numbers", "glue(int,int)"));
        assertTrue(below(BY_ARGUMENTS, explain("org.json.Numbers", "glue(int,int)")).get(0).contains("largest("));
        assertTrue(below(BY_ARGUMENTS, explain("org.json.Numbers", "glue(int[],int[])")).get(0).contains("concat("));
        assertFalse(explain("org.json.Numbers", "glue(int[],int[])").contains("largest("));
    }

    @Test
    void nullAndAnonymousClassesAreArgumentsToo() {
        assertTrue(below(BY_ARGUMENTS, explain("org.json.DocMapper", "fromJson(<null>,java.lang.Class<X>)")).stream()
                .anyMatch(l -> l.contains("readValue(")));
        assertTrue(below(BY_ARGUMENTS, explain("org.json.DocMapper", "enable(<anonymous org.json.Addon>)")).get(0).contains("register("));
    }

    @Test
    void lambdasAreMatchedByTheNumberOfTheirParameters() {
        String one = explain("org.json.Numbers", "run(()->1 < 2 ? \"a\" : \"b\",java.util.concurrent.Executor)");
        assertTrue(one.contains("later(") && !one.contains("then("), one);
        String two = explain("org.json.Numbers", "run((a,b)->a,java.util.concurrent.Executor)");
        assertTrue(two.contains("then(") && !two.contains("later("), two);
    }

    @Test
    void abbreviationsAndNamesWithoutTheirVerbAreSimilar() {
        assertEquals(List.of("length"), similar(lookup("Numbers.len")));
        assertEquals("max", similar(lookup("Numbers.maximum")).get(0));
        assertEquals("getFileName", similar(lookup("Numbers.filename")).get(0));
        assertEquals("getFirst", similar(lookup("Numbers.first")).get(0));
    }

    @Test
    void deprecatedMembersComeLaterAndProtectedOverloadsAreHidden() {
        assertEquals("putItems", similar(lookup("Numbers.appendItem")).get(0));
        String out = explain("org.json.Numbers", "loadParts(java.lang.String,boolean)");
        assertFalse(out.contains("protected"), out);
        assertTrue(out.contains("loadPart(String)\n"), out);
    }

    /** The example of the changelog. */
    @Test
    void theSameWordIsCloserThanOneWithTheSameStem() {
        assertEquals("readValue", similar(lookup("DocMapper.readJson")).get(0));
    }

    /** Agents write simple names; java.awt.List is not what they mean. */
    @Test
    void ofSeveralClassesTheOneClearlyMeantIsAskedForSuggestions() {
        String out = lookup("List.frst");
        assertTrue(out.startsWith("java.util.List (JDK "), out);
        assertTrue(similar(lookup("List.addd")).contains("add"), lookup("List.addd"));
        assertTrue(out.contains("Other classes named 'List'") && out.contains("java.awt.List"), out);
    }

    @Test
    void aConstantIsNotPreferredToAMethodForAMethodName() {
        assertEquals("toMillis", similar(lookup("TimeUnit.toMilliseconds")).get(0));
        assertFalse(explain("java.util.concurrent.TimeUnit", "toMilliseconds(long)").contains("MILLISECONDS"));
    }

    @Test
    void theConstantsOfAnEnumAreListed() {
        assertTrue(lookup("Thread.State.RUNING").contains("Enum constants: NEW, RUNNABLE, BLOCKED, WAITING, TIMED_WAITING, TERMINATED\n"));
    }

    @Test
    void swappedLettersAreOneTypo() {
        for (String typo : List.of("lenght", "legnth")) assertEquals("length", similar(lookup("Numbers." + typo)).get(0), typo);
        assertEquals("format", similar(lookup("java.lang.String.fomrat")).get(0));
    }

    @Test
    void aMisspelledProtectedMemberIsRecognized() {
        assertTrue(lookup("DocMapper._readAndClos").contains("_readAndClose("), lookup("DocMapper._readAndClos"));
    }

    @Test
    void aCloseSpellingDoesNotHideNamesThatShareTheWords() {
        assertTrue(similar(lookup("java.util.Map.computeIf")).containsAll(List.of("compute", "computeIfAbsent", "computeIfPresent")));
        assertTrue(similar(lookup("java.util.List.last")).containsAll(List.of("getLast", "addLast", "removeLast")));
        assertEquals("exists", similar(lookup("java.nio.file.Files.getExists")).get(0));
        assertEquals("from", similar(lookup("java.time.LocalDate.getFrom")).get(0));
    }
}
