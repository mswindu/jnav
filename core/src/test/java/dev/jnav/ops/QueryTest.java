package dev.jnav.ops;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryTest {
    @Test
    void fileNamesAsJnavPrintsThem() {
        assertEquals("org.x.RestClient", Query.interpretations("org/x/RestClient.java").get(0).classPart());
        assertEquals("RestClient", Query.interpretations("RestClient.java").get(0).classPart());
        assertNull(Query.interpretations("RestClient.class").get(0).member());
    }

    @Test
    void classOnlyThenMember() {
        List<Query> qs = Query.interpretations("RestClient.Builder");
        assertEquals(2, qs.size());
        assertEquals(new Query("RestClient.Builder", null, null), qs.get(0));
        assertEquals(new Query("RestClient", "Builder", null), qs.get(1));
    }

    @Test
    void methodWithParameterNamesGenericsAndVarargs() {
        List<Query> qs = Query.interpretations("`ObjectMapper.readValue(final String content, Class<T> type, int... flags)`");
        assertEquals(1, qs.size());
        assertEquals("ObjectMapper", qs.get(0).classPart());
        assertEquals("readValue", qs.get(0).member());
        assertEquals(List.of("String", "Class", "int[]"), qs.get(0).params());
    }

    @Test
    void hashAndMethodReference() {
        assertEquals("baseUrl", Query.interpretations("a.b.C#baseUrl").get(0).member());
        assertEquals("of", Query.interpretations("List::of").get(0).member());
    }

    @Test
    void constructors() {
        Query q = Query.interpretations("new ObjectMapper(JsonFactory)").get(0);
        assertEquals("ObjectMapper", q.classPart());
        assertEquals("<init>", q.member());
        assertEquals(List.of("JsonFactory"), q.params());
        assertEquals("<init>", Query.interpretations("com.x.Foo.<init>(int)").get(0).member());
        // without "new": the last name may also be a method
        assertEquals(List.of(new Query("com.x.Foo", "<init>", List.of("int")), new Query("com.x", "Foo", List.of("int"))),
                Query.interpretations("com.x.Foo(int)"));
        assertEquals(List.of(new Query("Foo", "<init>", List.of())), Query.interpretations("Foo()"));
    }

    @Test
    void dotsThatEndANameAreIgnored() {
        for (String s : new String[] {"Foo.", "Foo..", "Foo..class", "Foo.class.", "Foo..java"}) {
            assertEquals(List.of(new Query("Foo", null, null)), Query.interpretations(s), s);
        }
        for (String s : new String[] {"Foo.()", "Foo..class()", "Foo..java()"}) {
            assertEquals(List.of(new Query("Foo", "<init>", List.of())), Query.interpretations(s), s);
        }
        assertTrue(Query.interpretations(".").isEmpty() && Query.interpretations("..class()").isEmpty());
    }

    @Test
    void qualifiedParameterTypesAreShortened() {
        Query q = Query.interpretations("Foo.bar(java.util.List<java.lang.String>, java.util.Map.Entry)").get(0);
        assertEquals(List.of("List", "Entry"), q.params());
    }

    @Test
    void emptyQuery() {
        assertTrue(Query.interpretations("  ").isEmpty());
        assertNull(Query.interpretations("Foo").get(0).member());
    }

    @Test
    void arraysInEveryFormAreArrays() {
        for (String p : new String[] {"String[]", "String[] args", "String []args", "String args[]", "String... args", "String ... args"}) {
            assertEquals(List.of("String[]"), Query.interpretations("Foo.main(" + p + ")").get(0).params(), p);
        }
        assertEquals(List.of("int[][]"), Query.interpretations("Foo.fill(int[] grid[])").get(0).params());
    }

    @Test
    void quotesAroundTheWholeQueryAreRemoved() {
        for (String q : new String[] {"`Foo`", "\"Foo\"", "'Foo'", "\"`Foo`\"", " ` Foo ` "}) {
            assertEquals("Foo", Query.interpretations(q).get(0).classPart(), q);
        }
    }
}
