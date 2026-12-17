package dev.jnav.build;

import dev.jnav.config.MavenConfig;
import dev.jnav.util.Dirs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Maven remembers a failed download in the local repository and does not try again for a day: jnav runs it once more
 * with {@code -U}. Runs a fake Maven (a script set with {@code jnav maven --home}), never the real one.
 */
class MavenUpdateRetryTest {
    @TempDir
    Path dir;

    @AfterEach
    void cleanConfig() throws IOException {
        Files.deleteIfExists(MavenConfig.file());
    }

    static final String CACHED = "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-dependency-plugin:3.8.1:list "
            + "on project app: Could not resolve dependencies for project g:app:jar:1: Failure to find x:y:jar:1 in "
            + "https://repo.example/maven2 was cached in the local repository, resolution will not be reattempted until the "
            + "update interval of central has elapsed or updates are forced";

    static final String CACHED_39 = "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-dependency-plugin:3.8.1:list "
            + "on project app: Could not resolve dependencies for project g:app:jar:1: The following artifacts could not be "
            + "resolved: x:y:jar:1 (absent): x:y:jar:1 was not found in https://repo.example/maven2 during a previous attempt. "
            + "This failure was cached in the local repository and resolution is not reattempted until the update interval of "
            + "central has elapsed or updates are forced";
    static final String OFFLINE = "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-dependency-plugin:3.8.1:list "
            + "on project app: Could not resolve dependencies for project g:app:jar:1: Cannot access central "
            + "(https://repo.example/maven2) in offline mode and the artifact x:y:jar:1 has not been downloaded from it before.";

    /** What the fake Maven does without -U and with it: write the dependency list or not, print an error or not. */
    record Fake(boolean listPlain, String errorPlain, boolean listForced, String errorForced) {
        static final Fake FIXED_BY_U = new Fake(false, CACHED, true, null);
        static final Fake NEVER = new Fake(false, CACHED, false, CACHED);
        static final Fake ALWAYS = new Fake(true, null, true, null);
    }

    private record Run(ResolvedBuild result, List<String> calls) {
        long forced() {
            return calls.stream().filter(c -> (" " + c + " ").contains(" -U ")).count();
        }
    }

    private Path root;
    /** The fake Maven ignores jnav's extension, as a Maven that does not load it would: the plugin path is used. */
    private boolean pluginOnly;

    private Path root() throws IOException {
        if (root == null) {
            root = Files.createDirectories(dir.resolve("app"));
            Files.writeString(root.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId>"
                    + "<artifactId>app</artifactId><version>1</version></project>");
        }
        return root;
    }

    /** Resolves the build with a fake Maven that behaves as {@code fake}; {@code args} as with jnav maven --arg. */
    private Run resolve(Fake fake, List<String> args) throws IOException {
        Path root = root();
        Path work = Files.createDirectories(dir.resolve("work"));
        Path jar = Files.write(dir.resolve("y-1.jar"), new byte[0]);
        Path deps = Files.writeString(dir.resolve("deps-ready.txt"),
                "The following files have been resolved:\n   x:y:jar:1:compile:" + jar + "\n");
        // jnav's Maven extension writes the same list in its own format; with a failure, no jars and the error
        Files.writeString(dir.resolve("probe-ready.tsv"), "probe\t1\ndep\tx\ty\t\t1\tcompile\t" + jar + "\nend\n");
        Files.writeString(dir.resolve("probe-failed.tsv"), "probe\t1\nerror\tapp\tCould not resolve dependencies\nend\n");
        Path log = dir.resolve("calls.log");
        Files.deleteIfExists(log);
        Path home = fakeMaven(fake, deps, work.resolve("deps.txt"), log);
        MavenConfig.update(root, new MavenConfig.Entry(null, null, null, home.toString(), "3.8.1", args, null));
        ResolvedBuild r = MavenResolver.resolve(new BuildRoot(root, BuildRoot.Kind.MAVEN), "test-key", work);
        List<String> calls = Files.isRegularFile(log) ? Files.readAllLines(log, StandardCharsets.UTF_8) : List.of();
        return new Run(r, calls.stream().filter(l -> !l.isBlank()).toList());
    }

    private Path fakeMaven(Fake fake, Path deps, Path out, Path log) throws IOException {
        Path bin = Files.createDirectories(dir.resolve("maven/bin"));
        if (Dirs.isWindows()) {
            List<String> lines = new ArrayList<>(List.of(
                    "@echo off",
                    ">>\"" + log + "\" echo %*",
                    "set U=",
                    "for %%a in (%*) do if \"%%a\"==\"-U\" set U=1",
                    "if \"%U%\"==\"1\" goto forced"));
            lines.addAll(windowsBranch(fake.listPlain(), fake.errorPlain(), deps, out, probe(fake.listPlain()), probeOut(out)));
            lines.add(":forced");
            lines.addAll(windowsBranch(fake.listForced(), fake.errorForced(), deps, out, probe(fake.listForced()), probeOut(out)));
            Files.writeString(bin.resolve("mvn.cmd"), String.join("\r\n", lines) + "\r\n");
        } else {
            Files.writeString(bin.resolve("mvn"), String.join("\n",
                    "#!/bin/sh",
                    "echo \"$*\" >> '" + log + "'",
                    "case \" $* \" in",
                    "  *\" -U \"*) " + unixBranch(fake.listForced(), fake.errorForced(), deps, out, probe(fake.listForced()), probeOut(out)) + " ;;",
                    "  *) " + unixBranch(fake.listPlain(), fake.errorPlain(), deps, out, probe(fake.listPlain()), probeOut(out)) + " ;;",
                    "esac",
                    ""));
        }
        return bin.getParent();
    }

    private Path probe(boolean list) {
        return pluginOnly ? null : dir.resolve(list ? "probe-ready.tsv" : "probe-failed.tsv");
    }

    private static Path probeOut(Path listOut) {
        return listOut.resolveSibling("probe.tsv");
    }

    private static List<String> windowsBranch(boolean list, String error, Path deps, Path out, Path probe, Path probeOut) {
        List<String> lines = new ArrayList<>();
        if (probe != null) lines.add("copy /Y \"" + probe + "\" \"" + probeOut + "\" >nul");
        if (list) lines.add("copy /Y \"" + deps + "\" \"" + out + "\" >nul");
        if (error != null) {
            lines.add("echo " + error);
            lines.add("exit /b 1");
        } else {
            lines.add("exit /b 0");
        }
        return lines;
    }

    private static String unixBranch(boolean list, String error, Path deps, Path out, Path probe, Path probeOut) {
        String s = (probe != null ? "cp '" + probe + "' '" + probeOut + "'; " : "") + (list ? "cp '" + deps + "' '" + out + "'; " : "");
        return s + (error != null ? "echo '" + error + "'; exit 1" : "exit 0");
    }

    @Test
    void aRememberedFailureIsTriedOnceMoreWithForcedUpdates() throws IOException {
        Run run = resolve(Fake.FIXED_BY_U, List.of());
        assertEquals(2, run.calls().size(), run.calls().toString());
        assertFalse((" " + run.calls().get(0) + " ").contains(" -U "), run.calls().get(0));
        assertTrue((" " + run.calls().get(1) + " ").contains(" -U "), run.calls().get(1));
        assertEquals(1, run.result().artifacts().size(), run.result().toString());
        assertEquals(List.of(), run.result().failures());
        assertTrue(run.result().notes().stream().anyMatch(n -> n.contains("-U")), run.result().notes().toString());
    }

    @Test
    void theRetryWorksWithThePluginToo() throws IOException {
        pluginOnly = true;
        Run run = resolve(Fake.FIXED_BY_U, List.of());
        // the extension's run, then the plugin without and with -U
        assertEquals(3, run.calls().size(), run.calls().toString());
        assertTrue(run.calls().get(1).contains("maven-dependency-plugin") && !(" " + run.calls().get(1) + " ").contains(" -U "),
                run.calls().get(1));
        assertTrue(run.calls().get(2).contains("maven-dependency-plugin") && (" " + run.calls().get(2) + " ").contains(" -U "),
                run.calls().get(2));
        assertEquals(1, run.result().artifacts().size(), run.result().toString());
        assertTrue(run.result().notes().stream().anyMatch(n -> n.contains("-U")), run.result().notes().toString());
    }

    @Test
    void aFailureThatStaysIsReportedWithoutAskingForMinusU() throws IOException {
        Run run = resolve(Fake.NEVER, List.of());
        assertEquals(2, run.calls().size(), run.calls().toString());
        assertTrue(run.result().artifacts().isEmpty());
        String hint = String.valueOf(run.result().hint());
        assertTrue(hint.startsWith("some artifacts are not available"), hint);
        assertFalse(hint.contains("-U"), hint);
    }

    @Test
    void offlineMavenIsNotForcedAndTheHintSaysWhy() throws IOException {
        Run run = resolve(new Fake(false, OFFLINE, false, OFFLINE), List.of("-o"));
        assertEquals(1, run.calls().size(), run.calls().toString());
        String hint = String.valueOf(run.result().hint());
        assertTrue(hint.contains("offline") && hint.contains("-o") && hint.contains("maven.config"), hint);
        assertFalse(hint.contains("jnav status"), hint);
    }

    @Test
    void theMaven39MessageIsRecognisedToo() throws IOException {
        Run run = resolve(new Fake(false, CACHED_39, true, null), List.of());
        assertEquals(1, run.forced(), run.calls().toString());
        assertEquals(1, run.result().artifacts().size());
    }

    @Test
    void noUpdatesAndForcedUpdatesFromAnySourceAreRespected() throws IOException {
        assertEquals(0, resolve(Fake.NEVER, List.of("-nsu")).forced());
        assertEquals(0, resolve(Fake.NEVER, List.of("--offline")).forced());
        Files.createDirectories(root().resolve(".mvn"));
        Files.writeString(root().resolve(".mvn/maven.config"), "-U\n");
        Run run = resolve(Fake.FIXED_BY_U, List.of());
        assertEquals(1, run.calls().size(), run.calls().toString()); // Maven reads maven.config itself
    }

    @Test
    void aForcedRunWithFewerJarsIsNotTaken() throws IOException {
        Run run = resolve(new Fake(true, CACHED, false, CACHED), List.of());
        assertEquals(1, run.forced(), run.calls().toString());
        assertEquals(1, run.result().artifacts().size());
        assertFalse(run.result().notes().stream().anyMatch(n -> n.contains("-U")), run.result().notes().toString());
    }

    @Test
    void theSameFailureIsNotForcedAgainForADayAndTheHintSaysWhy() throws IOException {
        assertEquals(1, resolve(Fake.NEVER, List.of()).forced());
        Run again = resolve(Fake.NEVER, List.of());
        assertEquals(0, again.forced(), again.calls().toString());
        assertEquals(1, again.calls().size());
        String hint = String.valueOf(again.result().hint());
        assertTrue(hint.contains("remembers") && hint.contains("mvn -U"), hint);
    }

    @Test
    void anotherMavenSetupMayForceAgain() throws IOException {
        assertEquals(1, resolve(Fake.NEVER, List.of()).forced());
        assertEquals(1, resolve(Fake.NEVER, List.of("-Pcorp")).forced()); // e.g. the user fixed the settings
    }

    @Test
    void aFailureFixedByMinusUIsForcedAgainWhenItComesBack() throws IOException {
        assertEquals(1, resolve(Fake.FIXED_BY_U, List.of()).forced());
        assertEquals(1, resolve(Fake.FIXED_BY_U, List.of()).forced());
    }

    @Test
    void aForcedRunThatFailsWithTheSameNumberOfJarsIsNotTaken() throws IOException {
        Run run = resolve(new Fake(false, CACHED, false, "[ERROR] something else went wrong"), List.of());
        assertEquals(1, run.forced());
        assertFalse(run.result().notes().stream().anyMatch(n -> n.contains("-U")), run.result().notes().toString());
    }

    @Test
    void aRememberedFailureOfASiblingModuleIsNotForced() throws IOException {
        root = Files.createDirectories(dir.resolve("multi"));
        Files.writeString(root.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId>"
                + "<artifactId>parent</artifactId><version>1</version><packaging>pom</packaging>"
                + "<modules><module>app</module><module>core</module></modules></project>");
        for (String m : List.of("app", "core")) {
            Files.writeString(Files.createDirectories(root.resolve(m)).resolve("pom.xml"), "<project><modelVersion>4.0.0"
                    + "</modelVersion><parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version></parent>"
                    + "<artifactId>" + m + "</artifactId></project>");
        }
        String sibling = CACHED.replace("x:y:jar:1", "g:core:jar:1");
        Run run = resolve(new Fake(false, sibling, true, null), List.of());
        assertEquals(0, run.forced(), run.calls().toString());
    }

    @Test
    void forcedUpdatesInTheArgumentsAreNotRepeated() throws IOException {
        Run run = resolve(Fake.FIXED_BY_U, List.of("-U"));
        assertEquals(1, run.calls().size(), run.calls().toString());
        assertEquals(1, run.result().artifacts().size());
        assertFalse(run.result().notes().stream().anyMatch(n -> n.contains("-U")), run.result().notes().toString());
    }

    @Test
    void aGoodRunIsNotRepeated() throws IOException {
        Run run = resolve(Fake.ALWAYS, List.of());
        assertEquals(1, run.calls().size(), run.calls().toString());
        assertEquals(1, run.result().artifacts().size());
    }

    @Test
    void cachedFailuresAreRecognised() {
        assertTrue(MavenErrors.cachedFailure(CACHED));
        assertTrue(MavenErrors.cachedFailure("[ERROR] Failure to transfer x:y:pom:1 from https://repo.example was cached in the "
                + "local repository, resolution will not be reattempted until the update interval of corp has elapsed"));
        assertTrue(MavenErrors.cachedFailure(CACHED_39));
        assertFalse(MavenErrors.cachedFailure("[ERROR] Could not find artifact x:y:jar:1 in central"));
        assertFalse(MavenErrors.cachedFailure(""));
        assertFalse(MavenErrors.cachedFailure(null));
        assertEquals(java.util.Set.of("x:y"), MavenErrors.cachedFailureArtifacts(CACHED));
        assertEquals(java.util.Set.of("x:y"), MavenErrors.cachedFailureArtifacts(CACHED_39));
    }
}
