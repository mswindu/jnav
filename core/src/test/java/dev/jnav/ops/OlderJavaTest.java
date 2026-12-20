package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.JdkApi;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Lookups of JDK classes and members in a project that compiles for an older Java than the one jnav runs on. */
class OlderJavaTest {
    @TempDir
    Path dir;

    @BeforeEach
    void needsTheHistoryOfTheJdk() {
        assumeTrue(JdkApi.get().available(), "needs lib/ct.sym");
    }

    private String lookup(int javaRelease, String query) throws IOException {
        Path project = dir.resolve("java" + javaRelease);
        TestBuilds.buildForJava(project, javaRelease);
        Workspace ws = new Workspace(project, false);
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.CLI);
    }

    @Test
    void aMethodNewerThanTheProjectIsMarkedAboveItsCode() throws IOException {
        String out = lookup(17, "List.reversed");
        assertTrue(out.contains("WARNING: reversed appeared in Java 21 and is NOT available in Java 17, which this project compiles for.\n"), out);
        assertFalse(lookup(21, "List.reversed").contains("WARNING"));
        assertFalse(lookup(17, "List.isEmpty").contains("WARNING"));
    }

    @Test
    void aClassNewerThanTheProjectIsMarkedInItsOutline() throws IOException {
        String out = lookup(17, "java.util.SequencedCollection");
        assertTrue(out.contains("WARNING: this class appeared in Java 21 and is NOT available in Java 17"), out);
        assertFalse(lookup(21, "java.util.SequencedCollection").contains("WARNING"));
    }

    @Test
    void aFieldNewerThanTheProjectIsMarkedInItsDeclaration() throws IOException {
        String out = lookup(8, "BigInteger.TWO");
        assertTrue(out.lines().anyMatch(l -> l.startsWith("Declaration: ") && l.contains("Java 9+: NOT available in Java 8")), out);
        assertFalse(lookup(9, "BigInteger.TWO").contains("NOT available"));
        assertFalse(lookup(8, "BigInteger.ONE").contains("NOT available"));
    }

    @Test
    void theHistoryKnowsFieldsAndConstructors() {
        JdkApi api = JdkApi.get();
        assertEquals(9, api.fieldSince("java/math/BigInteger", "TWO", 8));
        assertEquals(null, api.fieldSince("java/math/BigInteger", "TWO", 9));
        assertEquals(null, api.fieldSince("java/math/BigInteger", "ONE", 8));
        // inherited from ObjectStreamConstants
        assertEquals(9, api.fieldSince("java/io/ObjectInputStream", "SERIAL_FILTER_PERMISSION", 8));
        String charset = "(Ljava/io/OutputStream;ZLjava/nio/charset/Charset;)V";
        assertEquals(10, api.methodSince("java/io/PrintStream", "<init>", charset, 8));
        assertEquals(null, api.methodSince("java/io/PrintStream", "<init>", charset, 10));
        // its superclass RuntimeException has had such a constructor all along: constructors are not inherited
        assertEquals(15, api.methodSince("java/util/NoSuchElementException", "<init>", "(Ljava/lang/String;Ljava/lang/Throwable;)V", 8));
    }
}
