package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.JdkApi;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Texts about JDK APIs newer than the Java release of the project. */
class ReleaseMessagesTest {
    @TempDir
    Path dir;

    @Test
    void explainErrorWarnsAboutJdkClassesAndPackagesNewerThanTheRelease() throws IOException {
        assumeTrue(JdkApi.get().available() && JdkApi.get().current() >= 22, "needs ct.sym of JDK 22+");
        TestBuilds.buildForJava(dir, 17);
        Workspace ws = new Workspace(dir, false);
        Resolver rs = new Resolver(ws.index(Duration.ofSeconds(30)), ws.modules());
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
