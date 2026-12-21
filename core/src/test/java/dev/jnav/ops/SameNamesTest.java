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
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Names that several classes share and none is the obvious one, and the forms in which a constructor is asked for. */
class SameNamesTest {
    @TempDir
    static Path dir;
    private static Workspace ws;
    private static ClassIndex ix;

    @BeforeAll
    static void project() throws IOException {
        Map<String, String> files = new HashMap<>();
        files.put("org/a/Zwidget.java", "package org.a; public interface Zwidget {}");
        files.put("org/b/Zwidget.java", "package org.b; public enum Zwidget { ONE }");
        files.put("org/lib/Greeter.java", TestBuilds.GREETER);
        for (int i = 10; i < 30; i++) files.put("org/many/p" + i + "/Thing.java", "package org.many.p" + i + "; public class Thing {}");
        Path project = dir.resolve("project");
        TestBuilds.build(project, TestBuilds.mainDep("org.x:names:1", TestBuilds.jarWithSources(Files.createDirectories(dir.resolve("repo")), "names-1", files)));
        ws = new Workspace(project, false);
        ix = ws.index(Duration.ofSeconds(10));
    }

    @AfterAll
    static void closeJars() {
        ZipsAccess.closeAll();
    }

    private static String lookup(String query) {
        return Lookup.run(ix, ws, query, false, Style.MCP);
    }

    private static final String ZWIDGETS = """
            2 classes match 'Zwidget'. Call again with the full name of the one you need:
            - org.a.Zwidget  (interface, org.x:names:1 (build: project))
            - org.b.Zwidget  (enum, org.x:names:1 (build: project))
            """;

    @Test
    void classesOfOneNameAreListedWithWhatTheyAre() {
        assertEquals(ZWIDGETS + "Example: java_lookup(\"org.a.Zwidget\")\n", lookup("Zwidget"));
    }

    @Test
    void theSourceOfAnAmbiguousNameAsksForTheFullNameToo() {
        assertTrue(SourceOp.run(ix, ws, "Zwidget", null, null, null, null, Style.MCP).startsWith(ZWIDGETS));
    }

    @Test
    void aLongListSaysHowManyAreLeft() {
        String out = lookup("Thing");
        assertTrue(out.startsWith("20 classes match 'Thing'."), out);
        assertEquals(15, out.lines().filter(l -> l.startsWith("- ")).count(), out);
        assertTrue(out.contains("... and 5 more.\n"), out);
    }

    @Test
    void aConstructorIsFoundInTheFormsAgentsWrite() {
        for (String query : new String[] {"new Greeter(String)", "Greeter(String)", "org.lib.Greeter(String)", "new org.lib.Greeter(String name)",
                "Greeter.<init>(String)", "Greeter#Greeter(String)", "Greeter.Greeter(String)", "Greeter::new(String)"}) {
            String out = lookup(query);
            assertTrue(out.startsWith("Constructors of org.lib.Greeter\n"), query + ": " + out);
            assertTrue(out.contains("public Greeter(String name) {"), query + ": " + out);
            assertTrue(out.contains("Other overloads:\n"), query + ": " + out);
        }
    }

    /** Not "Greeter has no member 'Inner'". */
    @Test
    void theConstructorOfANestedClassIsFoundByItsShortName() {
        for (String query : new String[] {"Greeter.Inner()", "org.lib.Greeter.Inner()", "new Greeter.Inner()"}) {
            assertTrue(lookup(query).startsWith("Constructor of org.lib.Greeter.Inner\n"), query + ": " + lookup(query));
        }
    }

    @Test
    void parametersThatNoOverloadHasListTheOnesThereAre() {
        String out = lookup("Greeter.hello(int)");
        assertTrue(out.contains("No overload with parameters (int). Available:\n"), out);
        assertTrue(out.contains("public String hello(String, int)   [also without the last parameter]"), out);
        assertFalse(out.contains("return "), out);
    }
}
