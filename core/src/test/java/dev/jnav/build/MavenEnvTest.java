package dev.jnav.build;

import dev.jnav.config.MavenConfig;
import dev.jnav.util.ProcAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Environment variables and properties for Maven: IntelliJ Runner settings, jnav maven --env, rc files, ${env.X}. */
class MavenEnvTest {
    private static final String NOPE = "JNAV_TEST_UNSET_VARIABLE_1";
    private static final String NOPE2 = "JNAV_TEST_UNSET_VARIABLE_2";

    @TempDir
    Path dir;

    @AfterEach
    void cleanConfig() throws IOException {
        Files.deleteIfExists(MavenConfig.file());
    }

    private Path build(String rel) throws IOException {
        Path b = Files.createDirectories(dir.resolve(rel));
        Files.writeString(b.resolve("pom.xml"), "<project><artifactId>x</artifactId></project>");
        return b;
    }

    private void idea(Path projectDir, String components) throws IOException {
        Path idea = Files.createDirectories(projectDir.resolve(".idea"));
        Files.writeString(idea.resolve("workspace.xml"), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<project version=\"4\">\n"
                + components + "\n</project>\n");
    }

    private Path settingsWith(String body) throws IOException {
        return Files.writeString(dir.resolve("settings-" + System.nanoTime() + ".xml"), "<settings>" + body + "</settings>");
    }

    private static final String RUNNER = """
            <component name="MavenRunner">
              <option name="environmentProperties">
                <map>
                  <entry key="%s" value="secret-value" />
                </map>
              </option>
              <option name="mavenProperties">
                <map>
                  <entry key="corp.flag" value="on" />
                  <entry key="https.proxyUser" value="u" />
                  <entry key="maven.repo.local" value="/elsewhere" />
                </map>
              </option>
              <option name="vmOptions" value="-Xmx2g -Djavax.net.ssl.trustStore=$PROJECT_DIR$/certs/ca.jks -Dhttps.proxyHost=proxy -Denv=prod" />
            </component>
            <component name="MavenImportPreferences">
              <option name="importingSettings">
                <MavenImportingSettings>
                  <option name="vmOptionsForImporter" value="-Dhttps.proxyPort=3128 -Dimport.only=1" />
                </MavenImportingSettings>
              </option>
            </component>
            """;

    @Test
    void intellijRunnerEnvironmentAndPropertiesArePassedToMaven() throws IOException {
        Path ws = dir.resolve("ws");
        Path app = build("ws/app");
        idea(ws, RUNNER.formatted(NOPE));
        MavenSetup s = MavenSetup.detect(app);

        assertEquals("secret-value", s.environment(new MavenSetup.Launcher("mvn", null, MavenSetup.Launcher.Kind.PATH)).get(NOPE));
        assertEquals("secret-value", s.env(NOPE));
        // importer: all -D; runner: network/TLS only (no -Denv=prod, no corp.flag); never maven.repo.local
        assertEquals(List.of("-Dhttps.proxyPort=3128", "-Dimport.only=1", "-Djavax.net.ssl.trustStore=" + ws + "/certs/ca.jks",
                "-Dhttps.proxyHost=proxy", "-Dhttps.proxyUser=u"), s.ideaProperties());
        assertTrue(s.args().containsAll(s.ideaProperties()));

        String described = String.join("\n", s.describe());
        assertTrue(described.contains(NOPE) && described.contains("Maven Runner"), described);
        assertFalse(described.contains("secret-value"), "values may be secrets: " + described);
        assertTrue(described.contains("-Dhttps.proxyHost") && !described.contains("=proxy"), described);
    }

    @Test
    void jnavEnvWinsOverIntellijAndChangesTheCacheKey() throws IOException {
        Path app = build("ws/app");
        idea(dir.resolve("ws"), RUNNER.formatted(NOPE));
        String before = MavenSetup.detect(app).fingerprint();
        MavenConfig.update(app, new MavenConfig.Entry(null, null, null, null, null, null, null, Map.of(NOPE, "from-jnav")));
        MavenSetup s = MavenSetup.detect(app);
        assertEquals("from-jnav", s.env(NOPE));
        assertNotEquals(before, s.fingerprint());
    }

    @Test
    void envEntriesMergeByNameAndCanBeRemovedOrCleared() throws IOException {
        Path app = build("ws/app");
        MavenConfig.update(dir.resolve("ws"), new MavenConfig.Entry(null, null, null, null, null, null, null, Map.of(NOPE, "a", NOPE2, "b")));
        MavenConfig.update(app, new MavenConfig.Entry(null, null, null, null, null, null, null, Map.of(NOPE2, "")));
        assertEquals("a", MavenSetup.detect(app).env(NOPE));
        assertNull(MavenSetup.detect(app).env(NOPE2), "an empty value removes the inherited variable");
        MavenConfig.update(app, new MavenConfig.Entry(null, null, null, null, null, null, null, Map.of()));
        assertNull(MavenSetup.detect(app).env(NOPE), "an empty map clears all inherited variables");
    }

    @Test
    void missingVariablesOfTheSettingsAreFoundAndExplained() throws IOException {
        Path settings = settingsWith("<servers><server><id>corp</id><username>${env." + NOPE + "}</username>"
                + "<password>${env." + NOPE2 + "}</password></server></servers>"
                + "<localRepository>${env." + NOPE + "}/repo</localRepository>");
        Path app = build("app");
        Path global = settingsWith("");
        MavenConfig.update(app, new MavenConfig.Entry(settings.toString(), global.toString(), null, null, null, null, null));
        MavenSetup s = MavenSetup.detect(app);
        assertEquals(Map.of(settings.toString(), List.of(NOPE, NOPE2)), s.missingEnv());
        assertTrue(String.join("\n", s.describe()).contains("${env." + NOPE2 + "}: NOT SET"));

        String hint = MavenErrors.hint("[ERROR] ... status code: 401, reason phrase: Unauthorized (401)", s);
        assertTrue(hint.startsWith(settings + " uses ${env." + NOPE + "}, ${env." + NOPE2 + "}"), hint);
        assertTrue(hint.contains("--env " + NOPE + "=<value>") && hint.contains("Maven also reports: the repository refused access"), hint);

        MavenConfig.update(app, new MavenConfig.Entry(null, null, null, null, null, null, null,
                Map.of(NOPE, dir.toString(), NOPE2, "p")));
        MavenSetup set = MavenSetup.detect(app);
        assertTrue(set.missingEnv().isEmpty());
        assertEquals(dir.resolve("repo").toString(), set.localRepo().value(), "${env.X} in <localRepository> uses jnav's variables");
    }

    @Test
    void variablesThatMavenResolvesAnywayAreNotMissing() throws IOException {
        Path settings = settingsWith("<!-- <password>${env." + NOPE + "}</password> -->"
                + "<url>${env.MAVEN_PROJECTBASEDIR}/repo</url><password>${env." + NOPE2 + "}</password>");
        Path app = build("app");
        Files.createDirectories(app.resolve(".mvn"));
        Files.writeString(app.resolve(".mvn/maven.config"), "-Denv." + NOPE2 + "=x\n");
        MavenConfig.update(app, new MavenConfig.Entry(settings.toString(), settingsWith("").toString(), null, null, null, null, null));
        assertTrue(MavenSetup.detect(app).missingEnv().isEmpty(), "comment, mvn's own variable, -Denv.X");
    }

    @Test
    void unrelatedFailureKeepsItsOwnReasonFirst() throws IOException {
        Path settings = settingsWith("<password>${env." + NOPE + "}</password>");
        Path app = build("app");
        MavenConfig.update(app, new MavenConfig.Entry(settings.toString(), settingsWith("").toString(), null, null, null, null, null));
        MavenSetup s = MavenSetup.detect(app);
        String pkix = MavenErrors.hint("PKIX path building failed", s);
        assertTrue(pkix.startsWith("Maven does not trust") && pkix.contains("Also: ") && pkix.contains(NOPE), pkix);
    }

    @Test
    void credentialsInUrlsAreHiddenInErrorText() {
        String s = MavenErrors.summary("[ERROR] Could not transfer artifact a:b:pom:1 from/to corp (https://bob:t0ken@nexus.corp/repo): 401", 400);
        assertFalse(s.contains("t0ken") || s.contains("bob"), s);
        assertTrue(s.contains("https://***@nexus.corp/repo"), s);
        assertEquals("http://***@h/x", MavenErrors.summary("http://bob:p@ss@h/x", 400));
        assertEquals("http://***", MavenErrors.summary("http://bob:cut-off-passw", 400), "cut before the host");
        for (String plain : List.of("http://h:8080/x", "'https://h:8443'", "http://h/a/b@1.0", "http://[::1]:80/x")) {
            assertEquals(plain, MavenErrors.summary(plain, 400));
        }
    }

    @Test
    void cmdMetacharactersAreQuotedOrRefused() {
        assertEquals("\"-Dp=a&b\"", dev.jnav.util.Proc.forCmd("-Dp=a&b"));
        assertEquals("\"-Dp=p4ss>out.txt\"", dev.jnav.util.Proc.forCmd("-Dp=p4ss>out.txt"));
        assertEquals("-Dp=a!b", dev.jnav.util.Proc.forCmd("-Dp=a!b"));
        assertNull(dev.jnav.util.Proc.forCmd("-Dp=%USERNAME%"));
        assertNull(dev.jnav.util.Proc.forCmd("-Dp=a\"b"));
    }

    @Test
    void rcFilesGiveOnlyExportedVariables() {
        Map<String, String> sh = MavenRc.parseSh(List.of(
                "# comment",
                "export NEXUS_USER=me",
                "NEXUS_PASSWORD=\"p w\"",
                "export NEXUS_PASSWORD",
                "LOCAL_ONLY=x",
                "export QUOTED='a b' # trailing",
                "export A1=1 B1=2",
                "C1=3; export C1",
                "set -a",
                "D1=4",
                "set +a",
                "E1=5",
                "echo F1=6"));
        assertEquals(Map.of("NEXUS_USER", "me", "NEXUS_PASSWORD", "p w", "QUOTED", "a b",
                "A1", "1", "B1", "2", "C1", "3", "D1", "4"), sh);
        Map<String, String> cmd = MavenRc.parseCmd(List.of("@echo off", "set NEXUS_USER=me", "SET \"NEXUS_PASSWORD=p w\"",
                "set QUOTED=\"x y\"", "rem set X=1"));
        assertEquals(Map.of("NEXUS_USER", "me", "NEXUS_PASSWORD", "p w", "QUOTED", "\"x y\""), cmd);
    }

    @Test
    void secretPropertiesAreMaskedInTheLog() {
        assertEquals("-Dnexus.password=***", ProcAccess.masked("-Dnexus.password=hunter2"));
        assertEquals("-Djavax.net.ssl.trustStorePassword=***", ProcAccess.masked("-Djavax.net.ssl.trustStorePassword=changeit"));
        assertEquals("-Dhttps.proxyHost=proxy", ProcAccess.masked("-Dhttps.proxyHost=proxy"));
        assertEquals("-s", ProcAccess.masked("-s"));
        assertEquals("\"-Dhttps.proxyPassword=***\"", ProcAccess.masked("\"-Dhttps.proxyPassword=a&b\""), "quoted for cmd.exe");
    }
}
