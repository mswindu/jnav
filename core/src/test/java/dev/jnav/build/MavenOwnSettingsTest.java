package dev.jnav.build;

import dev.jnav.config.MavenConfig;
import dev.jnav.util.Dirs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A settings file that lies in the project: Maven ignores it, jnav uses it before the user's usual settings. Runs a fake Maven (a script set with {@code jnav maven --home}), never the real one.
 */
class MavenOwnSettingsTest {
    private static final String UNREACHABLE = "[ERROR] Failed to execute goal x on project app: Could not transfer artifact "
            + "x:y:jar:1 from/to central: Connection refused";
    private static final String BROKEN_POM = "[ERROR] The build could not read 1 project: Non-parseable POM";

    /** Which settings the fake Maven succeeds with. */
    private enum Works { OWN, DEFAULT, NEVER }

    @TempDir
    Path dir;
    private Path root;

    @BeforeEach
    void build() throws IOException {
        root = Files.createDirectories(dir.resolve("app"));
        Files.writeString(root.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId>"
                + "<artifactId>app</artifactId><version>1</version></project>");
        assertTrue(Dirs.home().toString().contains("target"), "the test would replace the developer's own settings.xml");
        Files.createDirectories(defaultSettings().getParent());
        Files.writeString(defaultSettings(), "<settings/>");
    }

    @AfterEach
    void cleanHome() throws IOException {
        Files.deleteIfExists(defaultSettings());
        Files.deleteIfExists(MavenConfig.file());
    }

    private static Path defaultSettings() {
        return Dirs.home().resolve(".m2").resolve("settings.xml");
    }

    private Path own(String name, String text) throws IOException {
        Path f = root.resolve(name);
        Files.createDirectories(f.getParent());
        return Files.writeString(f, text);
    }

    private record Run(ResolvedBuild result, List<String> calls) {
        boolean ownUsed(int call) {
            return calls.get(call).contains(" -s ");
        }
    }

    private Run resolve(Works works, String error) throws IOException {
        Path jar = Files.write(dir.resolve("y-1.jar"), new byte[0]);
        Path deps = Files.writeString(dir.resolve("deps-ready.txt"),
                "The following files have been resolved:\n   x:y:jar:1:compile:" + jar + "\n");
        // jnav's Maven extension writes the same list in its own format; with a failure, no jars and the error
        Files.writeString(dir.resolve("probe-ready.tsv"), "probe\t1\ndep\tx\ty\t\t1\tcompile\t" + jar + "\nend\n");
        Files.writeString(dir.resolve("probe-failed.tsv"), "probe\t1\nerror\tapp\tCould not resolve dependencies\nend\n");
        Path log = dir.resolve("calls.log");
        Files.deleteIfExists(log);
        MavenConfig.update(root, new MavenConfig.Entry(null, null, null, fakeMaven(works, error, deps, log).toString(), "3.8.1", null, null));
        ResolvedBuild r = MavenResolver.resolve(new BuildRoot(root, BuildRoot.Kind.MAVEN), "test-key", dir.resolve("work"));
        return new Run(r, Files.readAllLines(log, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList());
    }

    /**
     * Writes the list to the file named by -DoutputFile (the plugin) or -Djnav.probe.out (jnav's extension) when the
     * settings are the ones that work.
     */
    private Path fakeMaven(Works works, String error, Path deps, Path log) throws IOException {
        Path bin = Files.createDirectories(dir.resolve("maven/bin"));
        if (Dirs.isWindows()) {
            Files.writeString(bin.resolve("mvn.cmd"), String.join("\r\n",
                    "@echo off",
                    ">>\"" + log + "\" echo %*",
                    "set S=DEFAULT",
                    "set O=",
                    "set P=",
                    ":next",
                    "if \"%~1\"==\"\" goto run",
                    "if \"%~1\"==\"-s\" set S=OWN",
                    // cmd splits arguments at '=' too
                    "if \"%~1\"==\"-DoutputFile\" set \"O=%~2\"",
                    "for /f \"tokens=1* delims==\" %%a in (\"%~1\") do if \"%%a\"==\"-DoutputFile\" if not \"%%b\"==\"\" set \"O=%%b\"",
                    "if \"%~1\"==\"-Djnav.probe.out\" set \"P=%~2\"",
                    "for /f \"tokens=1* delims==\" %%a in (\"%~1\") do if \"%%a\"==\"-Djnav.probe.out\" if not \"%%b\"==\"\" set \"P=%%b\"",
                    "shift",
                    "goto next",
                    ":run",
                    "if \"%S%\"==\"" + works + "\" goto good",
                    "if defined P copy /Y \"" + dir.resolve("probe-failed.tsv") + "\" \"%P%\" >nul",
                    "echo " + error,
                    "exit /b 1",
                    ":good",
                    "if defined P copy /Y \"" + dir.resolve("probe-ready.tsv") + "\" \"%P%\" >nul",
                    "if defined O copy /Y \"" + deps + "\" \"%O%\" >nul",
                    "exit /b 0") + "\r\n");
        } else {
            Files.writeString(bin.resolve("mvn"), String.join("\n",
                    "#!/bin/sh",
                    "echo \"$*\" >> '" + log + "'",
                    "S=DEFAULT",
                    "O=; P=",
                    "for a in \"$@\"; do case \"$a\" in -s) S=OWN ;; -DoutputFile=*) O=\"${a#-DoutputFile=}\" ;;"
                            + " -Djnav.probe.out=*) P=\"${a#-Djnav.probe.out=}\" ;; esac; done",
                    "if [ \"$S\" = " + works + " ]; then",
                    "  [ -n \"$P\" ] && cp '" + dir.resolve("probe-ready.tsv") + "' \"$P\"",
                    "  [ -n \"$O\" ] && cp '" + deps + "' \"$O\"",
                    "  exit 0",
                    "fi",
                    "[ -n \"$P\" ] && cp '" + dir.resolve("probe-failed.tsv") + "' \"$P\"",
                    "echo '" + error + "'",
                    "exit 1",
                    ""));
        }
        return bin.getParent();
    }

    @Test
    void theProjectsSettingsAreUsedFirst() throws IOException {
        Path own = own("settings.xml", "<settings/>");
        Run run = resolve(Works.OWN, UNREACHABLE);
        assertEquals(1, run.calls().size(), run.calls().toString());
        assertTrue(run.ownUsed(0) && run.calls().get(0).contains(own.toString()), run.calls().get(0));
        assertEquals(1, run.result().artifacts().size());
        assertEquals(own.toString(), MavenSetup.detect(root).settings().value());
    }

    @Test
    void whateverFailsWithThemTheUsualOnesAreTried() throws IOException {
        Path own = own("settings.xml", "<settings/>");
        for (String error : List.of(UNREACHABLE, BROKEN_POM)) {
            Run run = resolve(Works.DEFAULT, error);
            assertEquals(2, run.calls().size(), run.calls().toString());
            assertFalse(run.ownUsed(1), run.calls().get(1));
            assertEquals(1, run.result().artifacts().size());
            assertEquals(List.of(), run.result().failures());
            assertTrue(run.result().notes().stream().anyMatch(n -> n.contains(own.toString())), run.result().notes().toString());
        }
    }

    @Test
    void withoutAFileInTheProjectTheUsualSettingsAreTriedOnce() throws IOException {
        assertEquals(1, resolve(Works.NEVER, UNREACHABLE).calls().size());
    }

    @Test
    void eachFileJnavMayUseIsInTheCacheKey() throws IOException {
        own("settings.xml", "<settings/>");
        String before = MavenSetup.detect(root).fingerprint();
        assertEquals(before, MavenSetup.detect(root).fingerprint());
        own("settings.xml", "<settings><mirrors/></settings>");
        String changed = MavenSetup.detect(root).fingerprint();
        assertNotEquals(before, changed);
        Files.writeString(defaultSettings(), "<settings><mirrors/></settings>");
        assertNotEquals(changed, MavenSetup.detect(root).fingerprint());
    }

    @Test
    void jnavMavenReplacesThem() throws IOException {
        own("settings.xml", "<settings/>");
        // for a folder of projects at once; the file may well be the user's usual one
        MavenConfig.update(dir, new MavenConfig.Entry(defaultSettings().toString(), null, null, null, null, null, null));
        Run run = resolve(Works.NEVER, UNREACHABLE);
        assertEquals(1, run.calls().size(), run.calls().toString());
        assertTrue(run.calls().get(0).contains("-s " + defaultSettings()), run.calls().get(0));
    }

    @Test
    void theyWinOverIntellijSettings() throws IOException {
        Path own = own("settings.xml", "<settings/>");
        Path idea = Files.writeString(dir.resolve("idea.xml"), "<settings/>");
        own(".idea/workspace.xml", "<project><component name=\"MavenImportPreferences\"><option name=\"generalSettings\"><MavenGeneralSettings>"
                + "<option name=\"userSettingsFile\" value=\"" + idea + "\"/></MavenGeneralSettings></option></component></project>");
        assertEquals(own.toString(), MavenSetup.detect(root).settings().value());
        assertEquals(idea.toString(), MavenSetup.detect(root).withoutOwnSettings().settings().value());
    }

    @Test
    void theProjectsSettingsDoNotMoveTheLocalRepository() throws IOException {
        own("settings.xml", "<settings><localRepository>.m2/repository</localRepository></settings>");
        String usual = Dirs.home().resolve(".m2").resolve("repository").toString();
        Run run = resolve(Works.OWN, UNREACHABLE);
        assertTrue(run.calls().get(0).contains("-Dmaven.repo.local=" + usual), run.calls().get(0));
        assertEquals(usual, MavenSetup.detect(root).localRepo().value());
    }

    @Test
    void mavenConfigReplacesThem() throws IOException {
        own("settings.xml", "<settings/>");
        Path chosen = Files.writeString(dir.resolve("chosen.xml"), "<settings/>");
        own(".mvn/maven.config", "-s\n" + chosen + "\n");
        Run run = resolve(Works.NEVER, UNREACHABLE);
        assertEquals(1, run.calls().size(), run.calls().toString());
    }

    @Test
    void whenBothFailTheHintNamesBothAndTheMissingVariable() throws IOException {
        Path own = own("settings.xml", "<settings><servers><server><password>${env.JNAV_TEST_NO_SUCH}</password></server></servers></settings>");
        String hint = String.valueOf(resolve(Works.NEVER, UNREACHABLE).result().hint());
        assertTrue(hint.contains(defaultSettings().toString()), hint);
        assertTrue(hint.contains(own.toString()), hint);
        assertTrue(hint.contains("${env.JNAV_TEST_NO_SUCH}"), hint);
    }

    @Test
    void theFileIsFoundUnderUsualNamesButNeverGuessedAmongSeveral() throws IOException {
        own("checkstyle-settings.xml", "<module/>"); // not Maven's
        assertEquals(defaultSettings().toString(), MavenSetup.detect(root).settings().value());
        Path dev = own("settings-dev.xml", "<settings/>");
        assertEquals(dev.toString(), MavenSetup.detect(root).settings().value());
        own("settings-prod.xml", "<settings/>");
        assertEquals(defaultSettings().toString(), MavenSetup.detect(root).settings().value());
        Path named = own(".mvn/settings.xml", "<settings/>");
        assertEquals(named.toString(), MavenSetup.detect(root).settings().value());
    }

    @Test
    void statusSaysWhatComesNextAndHowToChooseAnother() throws IOException {
        Path own = own("settings.xml", "<settings/>");
        String lines = String.join("\n", MavenSetup.detect(root).describe());
        assertTrue(lines.contains("settings.xml: " + own + " (found in the project); if Maven fails with it: " + defaultSettings()), lines);
        assertTrue(lines.contains("jnav maven \"" + root + "\" --settings <file>"), lines);
    }
}
