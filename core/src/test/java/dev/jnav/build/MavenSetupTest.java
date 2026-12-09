package dev.jnav.build;

import dev.jnav.config.MavenConfig;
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

class MavenSetupTest {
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

    private void ideaWorkspace(Path projectDir, String generalOptions) throws IOException {
        Path idea = Files.createDirectories(projectDir.resolve(".idea"));
        Files.writeString(idea.resolve("workspace.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project version="4">
                  <component name="MavenImportPreferences">
                    <option name="generalSettings">
                      <MavenGeneralSettings>
                %s
                      </MavenGeneralSettings>
                    </option>
                  </component>
                </project>
                """.formatted(generalOptions));
    }

    @Test
    void mavenConfigArgumentsInBothLineForms() {
        Map<String, String> a = MavenSetup.parseArgs(List.of("-s", "conf/settings.xml", "-Dmaven.repo.local=/r", "-gs", "/g.xml"), dir);
        assertEquals(dir.resolve("conf/settings.xml").normalize().toString(), a.get("settings"));
        assertEquals(Path.of("/r").toAbsolutePath().normalize().toString(), Path.of(a.get("repo")).toAbsolutePath().normalize().toString());
        assertEquals(Path.of("/g.xml").toAbsolutePath().normalize().toString(), Path.of(a.get("globalSettings")).toAbsolutePath().normalize().toString());
        assertEquals(dir.resolve("s.xml").toString(), MavenSetup.parseArgs(List.of("--settings=s.xml"), dir).get("settings"));
    }

    @Test
    void projectMavenConfigIsFoundUpwardsAndNotPassedAgain() throws IOException {
        Path ws = dir.resolve("ws");
        Path app = build("ws/app");
        Files.createDirectories(ws.resolve(".mvn"));
        Files.writeString(ws.resolve(".mvn/maven.config"), "-s\nsettings-corp.xml\n");
        MavenSetup s = MavenSetup.detect(app);
        assertEquals(ws.resolve(".mvn/maven.config"), s.mavenConfigFile);
        // Maven resolves a relative -s against its working directory, the build root
        assertEquals(app.resolve("settings-corp.xml").toString(), s.settings().value());
        assertTrue(s.settings().source().startsWith("project"));
        assertFalse(s.args().contains("-s"), "Maven reads maven.config itself");
    }

    @Test
    void intellijSettingsAreUsedWhenNothingElseIsSet() throws IOException {
        Path settings = Files.writeString(dir.resolve("corp-settings.xml"), "<settings/>");
        Path ws = dir.resolve("workspace");
        Path app = build("workspace/repositories/app");
        ideaWorkspace(ws, """
                        <option name="localRepository" value="$PROJECT_DIR$/m2" />
                        <option name="mavenHomeTypeForPersistence" value="BUNDLED3" />
                        <option name="userSettingsFile" value="%s" />
                """.formatted(settings));
        MavenSetup s = MavenSetup.detect(app);
        assertEquals(settings.toString(), s.settings().value());
        assertTrue(s.settings().source().startsWith("IntelliJ"));
        assertEquals(ws.resolve("m2").toString(), s.localRepo().value());
        assertEquals(List.of("-s", settings.toString(), "-Dmaven.repo.local=" + ws.resolve("m2")), s.args());
    }

    @Test
    void intellijLegacyMavenHomeAndUnknownMacros() throws IOException {
        ideaWorkspace(dir, """
                        <option name="mavenHome" value="/opt/maven" />
                        <option name="userSettingsFile" value="$UNKNOWN$/s.xml" />
                """);
        IdeaMaven.Settings s = IdeaMaven.of(build("a"));
        assertEquals("CUSTOM", s.homeType());
        assertEquals("/opt/maven", s.customHome());
        assertNull(s.userSettingsFile());
    }

    @Test
    void jnavOptionsWinAndDeeperDirectoriesOverrideFields() throws IOException {
        Path settingsA = Files.writeString(dir.resolve("a.xml"), "<settings/>");
        Path settingsB = Files.writeString(dir.resolve("b.xml"), "<settings><localRepository>${user.home}/r</localRepository></settings>");
        Path app1 = build("ws/app1");
        Path app2 = build("ws/app2");
        ideaWorkspace(dir.resolve("ws"), "<option name=\"userSettingsFile\" value=\"" + settingsB + "\" />");
        MavenConfig.update(dir.resolve("ws"), new MavenConfig.Entry(settingsA.toString(), null, null, null, null, List.of("-Pcorp"), null));
        MavenConfig.update(app2, new MavenConfig.Entry(settingsB.toString(), null, null, null, "3.6.0", null, true));

        MavenSetup s1 = MavenSetup.detect(app1);
        assertEquals(settingsA.toString(), s1.settings().value());
        assertEquals(List.of("-s", settingsA.toString(), "-Pcorp"), s1.args());
        assertNull(s1.pluginVersion());
        assertFalse(s1.compileAllowed());

        MavenSetup s2 = MavenSetup.detect(app2);
        assertEquals(settingsB.toString(), s2.settings().value());
        assertTrue(s2.args().contains("-Pcorp"), "args come from the workspace entry");
        assertEquals("3.6.0", s2.pluginVersion());
        assertTrue(s2.compileAllowed());
        assertEquals(Path.of(System.getProperty("user.home"), "r").toString(), s2.localRepo().value());
        assertEquals(List.of("3.6.0"), MavenResolver.pluginVersions(s2, app2));
    }

    @Test
    void fingerprintFollowsTheSettingsFileContent() throws IOException {
        Path settings = Files.writeString(dir.resolve("s.xml"), "<settings/>");
        Path app = build("app");
        MavenConfig.update(app, new MavenConfig.Entry(settings.toString(), null, null, null, null, null, null));
        String before = MavenSetup.detect(app).fingerprint();
        assertEquals(before, MavenSetup.detect(app).fingerprint());
        Files.writeString(settings, "<settings><mirrors/></settings>");
        assertNotEquals(before, MavenSetup.detect(app).fingerprint());
    }

    @Test
    void oddPathsInMavenConfigNeverThrow() throws IOException {
        Path app = build("odd");
        Files.createDirectories(app.resolve(".mvn"));
        // quoted path with spaces on one line (old Maven style) and an invalid path
        Files.writeString(app.resolve(".mvn/maven.config"), "-s \"C:/My Settings/s.xml\"\n-gs\nbad\u0000path\n");
        MavenSetup s = MavenSetup.detect(app);
        assertTrue(s.settings().value().endsWith("s.xml") && s.settings().value().contains("My Settings"), s.settings().value());
        s.fingerprint();
        s.describe();
        BuildInputs.key(new BuildRoot(app, BuildRoot.Kind.MAVEN));
    }

    @Test
    void mavenConfigLinesAreWholeArguments() throws IOException {
        Path app = build("spaces");
        Files.createDirectories(app.resolve(".mvn"));
        Files.writeString(app.resolve(".mvn/maven.config"), "-s\nconf dir/settings.xml\n-Dmaven.repo.local=repo dir\n");
        MavenSetup s = MavenSetup.detect(app);
        assertEquals(app.resolve("conf dir/settings.xml").toString(), s.settings().value());
        assertEquals(app.resolve("repo dir").toString(), s.localRepo().value());
    }

    @Test
    void mavenArgsAreSplitLikeAShell() {
        assertEquals(List.of("-s", "C:\\My Settings\\s.xml", "-Pcorp", ""),
                MavenSetup.splitCommandLine("-s \"C:\\My Settings\\s.xml\"  -Pcorp ''"));
        assertEquals(List.of("-Pcorp", "-X"), MavenSetup.withoutSettings(List.of("-s", "a.xml", "-Pcorp", "--global-settings=g.xml", "-X")));
    }

    @Test
    void noArgsInADeeperDirectoryClearsInheritedArguments() throws IOException {
        Path app = build("ws/app");
        MavenConfig.update(dir.resolve("ws"), new MavenConfig.Entry(null, null, null, null, null, List.of("-Pcorp"), null));
        MavenConfig.update(app, new MavenConfig.Entry(null, null, null, null, null, List.of(), null));
        assertEquals(List.of(), MavenSetup.detect(app).args());
    }

    @Test
    void anotherMavenHomeChangesTheCacheKey() throws IOException {
        Path app = build("home");
        String before = MavenSetup.detect(app).fingerprint();
        Path home = Files.createDirectories(dir.resolve("maven/bin"));
        MavenConfig.update(app, new MavenConfig.Entry(null, null, null, home.getParent().toString(), null, null, null));
        assertNotEquals(before, MavenSetup.detect(app).fingerprint());
    }

    @Test
    void resetRemovesTheEntry() throws IOException {
        Path app = build("app");
        MavenConfig.update(app, new MavenConfig.Entry(null, null, null, null, "3.7.0", null, null));
        assertTrue(MavenConfig.reset(app));
        assertTrue(MavenConfig.forDir(app).entry().isEmpty());
        assertFalse(MavenConfig.reset(app));
    }

    @Test
    void pluginVersionsDefaultChain() throws IOException {
        Path app = build("app");
        Path repo = dir.resolve("repo");
        for (String v : List.of("2.8", "3.6.1", "3.10.0", "3.11.0")) {
            Path d = Files.createDirectories(repo.resolve("org/apache/maven/plugins/maven-dependency-plugin").resolve(v));
            if (!v.equals("3.11.0")) Files.writeString(d.resolve("maven-dependency-plugin-" + v + ".jar"), "");
        }
        assertEquals("3.10.0", MavenResolver.newestLocalPlugin(repo), "3.11.0 has no jar, 2.8 is too old");
        MavenConfig.update(app, new MavenConfig.Entry(null, null, repo.toString(), null, null, null, null));
        List<String> vs = MavenResolver.pluginVersions(MavenSetup.detect(app), app);
        assertEquals(List.of(MavenResolver.DEFAULT_PLUGIN_VERSION, MavenResolver.PROJECT_PLUGIN_VERSION, "3.10.0"), vs);
        assertTrue(MavenResolver.compareVersions("3.10.0", "3.9.1") > 0);
        assertTrue(MavenResolver.compareVersions("3.0", "3.0.0") == 0);
        assertTrue(MavenResolver.compareVersions("3.0-alpha-1", "3.0") < 0);
    }
}
