package dev.jnav.build;

import dev.jnav.util.Proc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MavenErrorsTest {
    @TempDir
    Path dir;

    @Test
    void pluginUnavailableOnlyWhenThePluginItselfFails() {
        assertTrue(MavenErrors.pluginUnavailable("[ERROR] Plugin org.apache.maven.plugins:maven-dependency-plugin:3.8.1 or one of its "
                + "dependencies could not be resolved: Failed to read artifact descriptor"));
        assertTrue(MavenErrors.pluginUnavailable("[ERROR] Failed to execute goal org.apache.maven.plugins:maven-dependency-plugin:3.8.1:list "
                + "(default-cli): The plugin org.apache.maven.plugins:maven-dependency-plugin:3.8.1 requires Maven version 3.6.3"));
        assertFalse(MavenErrors.pluginUnavailable("[ERROR] Failed to execute goal org.apache.maven.plugins:maven-dependency-plugin:3.8.1:list "
                + "(default-cli) on project app: Could not resolve dependencies for project demo:app:jar:1.0-SNAPSHOT: The following "
                + "artifacts could not be resolved: demo:core:jar:1.0-SNAPSHOT (absent)"));
    }

    @Test
    void hintsNameTheSettingsAndTheFix() {
        MavenSetup s = MavenSetup.detect(dir);
        String central = MavenErrors.hint("[ERROR] Could not transfer artifact x:y:pom:1 from/to central (https://repo.maven.apache.org/maven2): "
                + "Unknown host repo.maven.apache.org", s);
        assertTrue(central.contains("Maven Central") && central.contains("jnav maven \"" + dir + "\" --settings"), central);
        String missing = MavenErrors.hint("[ERROR] Could not find artifact x:y:jar:1 in central (https://repo.maven.apache.org/maven2)", s);
        assertTrue(missing.startsWith("some artifacts are not available") && missing.contains("If they come from a corporate"), missing);
        assertTrue(MavenErrors.network("java.net.UnknownHostException: nexus.corp"));
        assertFalse(MavenErrors.network("Could not find artifact x:y:jar:1"));
        assertTrue(MavenErrors.hint("PKIX path building failed: unable to find valid certification path", s).contains("certificate"));
        assertTrue(MavenErrors.hint("status code: 401, reason phrase: Unauthorized", s).contains("401"));
        assertNull(MavenErrors.hint("[ERROR] COMPILATION ERROR", s));
    }

    @Test
    void notStartedMeansNoMavenErrorLines() {
        assertTrue(MavenErrors.notStarted(new Proc.Result(1, false, "Exception in thread \"main\" java.net.UnknownHostException: repo")));
        assertTrue(MavenErrors.notStarted(new Proc.Result(9009, false, "'mvn' is not recognized as an internal or external command")));
        assertFalse(MavenErrors.notStarted(new Proc.Result(1, false, "[ERROR] Failed to execute goal")));
        assertFalse(MavenErrors.notStarted(new Proc.Result(0, false, "")));
    }

    @Test
    void everyWayToSayThatThePluginIsMissingIsRecognised() {
        String plugin = "[ERROR] Plugin org.apache.maven.plugins:maven-dependency-plugin:3.8.1 ";
        for (String line : new String[] {plugin + "or one of its dependencies could not be resolved",
                plugin + "requires Maven version 3.6.3", plugin + "not found in any plugin repository: plugin not found",
                "[ERROR] Error resolving version for plugin 'org.apache.maven.plugins:maven-dependency-plugin' from the repositories",
                "[ERROR] No plugin found for prefix 'dependency' in the current project", plugin + ": unable to load the mojo 'list'",
                plugin + ": Failed to read artifact descriptor", "[ERROR] Could not find goal 'list' in plugin org.apache.maven.plugins:maven-dependency-plugin:2.1"}) {
            assertTrue(MavenErrors.pluginUnavailable("[INFO] x\n" + line + "\n"), line);
        }
        assertFalse(MavenErrors.pluginUnavailable("[ERROR] Plugin org.acme:other-plugin:1 or one of its dependencies could not be resolved"));
    }

    @Test
    void theSummaryHoldsTheErrorsWithoutMavensAdviceAndPasswords() {
        String out = """
                [INFO] Scanning for projects...
                [WARNING] something old
                WARNING: A restricted method in java.lang.System has been called

                [ERROR] Non-resolvable parent POM: http://bob:S3cret@repo.example/x
                [ERROR] second
                [ERROR]
                [ERROR] To see the full stack trace of the errors, re-run Maven with the -e switch.
                [ERROR] Re-run Maven using the -X switch to enable full debug logging.
                [ERROR] For more information about the errors and possible solutions, please read the following articles:
                [ERROR] [Help 1] http://cwiki.apache.org/confluence/x
                [ERROR] -> [Help 1]
                """;
        assertEquals("[ERROR] Non-resolvable parent POM: http://***@repo.example/x | [ERROR] second", MavenErrors.summary(out, 400));
        assertEquals("", MavenErrors.summary("[INFO] fine\n", 400));
        assertTrue(MavenErrors.summary("[ERROR] " + "x".repeat(500), 100).length() <= 103);
    }

    @Test
    void aMissingSettingsFileAndAMissingParentHaveHintsOfTheirOwn() {
        MavenSetup s = MavenSetup.detect(dir);
        assertTrue(MavenErrors.hint("[ERROR] Error executing Maven.\n[ERROR] The specified user settings file does not exist: /x/settings.xml", s)
                .startsWith("the settings.xml Maven was given does not exist"));
        assertTrue(MavenErrors.hint("[ERROR] Non-resolvable parent POM for g:a:1: Could not find artifact g:p:pom:1", s)
                .startsWith("a parent or BOM POM could not be downloaded"));
    }
}
