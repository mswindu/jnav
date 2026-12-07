package dev.jnav.ops;

import dev.jnav.index.ClassIndex;
import dev.jnav.index.JdkApi;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Texts about JDK APIs newer than the Java release of the project's builds. */
class ReleaseMessagesTest {
    @TempDir
    Path dir;

    private ClassIndex jdkOnly(Workspace ws) {
        return ws.index(Duration.ZERO);
    }

    @Test
    void buildsWithDifferentReleasesAreNamed() {
        Workspace ws = new Workspace(dir, false);
        Map<String, Integer> releases = new LinkedHashMap<>();
        releases.put("legacy", 11);
        releases.put("app", 17);
        Resolver rs = new Resolver(jdkOnly(ws), releases);
        assertEquals(11, rs.target());
        assertNull(rs.unavailable(9));
        assertEquals("NOT available in build legacy (Java 11); available in build app (Java 17). "
                + "Pass project_dir of the build you are working in to see only its release", rs.unavailable(16));
        assertEquals("NOT available in Java 11 or 17, which the builds of this project compile for", rs.unavailable(21));
        assertEquals("NOT available in Java 17, which this project compiles for", new Resolver(jdkOnly(ws), 17).unavailable(21));
    }

    @Test
    void explainErrorWarnsAboutJdkClassesAndPackagesNewerThanTheRelease() {
        assumeTrue(JdkApi.get().available() && JdkApi.get().current() >= 22, "needs ct.sym of JDK 22+");
        Workspace ws = new Workspace(dir, false);
        Resolver rs = new Resolver(jdkOnly(ws), 17);
        String cls = ExplainError.explainClass(rs, ws, "SequencedMap", Style.CLI);
        assertTrue(cls.contains("WARNING: java.util.SequencedMap appeared in Java 21"), cls);
        assertTrue(cls.contains("An import will not fix the error"), cls);
        String pkg = ExplainError.explainPackage(rs, ws, "java.lang.foreign", null);
        assertTrue(pkg.contains("is part of the JDK since Java") && pkg.contains("NOT available in Java 17"), pkg);
        assertTrue(!pkg.contains("dependency of build"), pkg);
        String old = ExplainError.explainPackage(rs, ws, "java.sql", null);
        assertTrue(old.contains("module java.sql") && old.contains("requires java.sql;"), old);
    }
}
