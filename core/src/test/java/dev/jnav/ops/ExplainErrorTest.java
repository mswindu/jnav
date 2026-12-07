package dev.jnav.ops;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExplainErrorTest {
    @Test
    void javacGradleAndMavenFormats() {
        String out = String.join("\n",
                "C:\\work\\App.java:12: error: cannot find symbol",
                "        client.timeout(5);",
                "              ^",
                "  symbol:   method timeout(int)",
                "  location: variable client of type org.x.Client<String>",
                "[ERROR] /w/App.java:[20,13] method readValue in class com.f.ObjectMapper cannot be applied to given types;",
                "[ERROR]   required: java.lang.String,java.lang.Class<T>",
                "[ERROR]   found:    int",
                "App.java:3: error: package javax.persistence does not exist",
                "App.java:4: error: no suitable constructor found for Foo(String,int)",
                "Impl.java:1: error: Impl is not abstract and does not override abstract method run(String) in org.x.Task");
        List<ExplainError.Problem> ps = ExplainError.parse(out);
        assertEquals(5, ps.size());

        assertEquals("symbol:method", ps.get(0).kind());
        assertEquals("org.x.Client", ps.get(0).type());
        assertEquals("timeout", ps.get(0).name());
        assertEquals("App.java:12", ps.get(0).where());

        assertEquals("apply", ps.get(1).kind());
        assertEquals("com.f.ObjectMapper", ps.get(1).type());
        assertEquals("readValue", ps.get(1).name());
        assertEquals(1, ps.get(1).argCount());
        assertEquals("App.java:20", ps.get(1).where());

        assertEquals("package", ps.get(2).kind());
        assertEquals("javax.persistence", ps.get(2).type());

        assertEquals("<init>", ps.get(3).name());
        assertEquals("Foo", ps.get(3).type());
        assertEquals(2, ps.get(3).argCount());

        assertEquals("abstract", ps.get(4).kind());
        assertEquals("org.x.Task", ps.get(4).type());
    }
}
