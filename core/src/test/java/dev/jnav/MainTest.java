package dev.jnav;

import dev.jnav.config.MavenConfig;
import dev.jnav.config.Trust;
import dev.jnav.index.ZipsAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The commands a person types: options, exit codes, what goes to stdout and what to stderr. No build tool runs. */
class MainTest {
    private static final String ERROR = """
            App.java:9: error: cannot find symbol
              symbol:   method helo(String)
              location: class org.lib.Greeter
            """;

    @TempDir
    Path dir;
    private Path project;

    private record Result(int code, String out, String err) {}

    private static Result jnav(String... args) {
        return withInput("", args);
    }

    private static Result withInput(String input, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new Main(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run(args);
        return new Result(code, out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"), err.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }

    private static String answer(String... args) {
        Result r = jnav(args);
        assertEquals(0, r.code(), r.err());
        assertEquals("", r.err());
        return r.out();
    }

    /** Wrong usage: exit code 2 and nothing on stdout, where a script would take it for the answer. */
    private static String rejected(String... args) {
        Result r = jnav(args);
        assertEquals(2, r.code(), r.out() + r.err());
        assertEquals("", r.out());
        assertTrue(r.err().startsWith("jnav: ") && r.err().endsWith("Run 'jnav help' for usage.\n"), r.err());
        return r.err();
    }

    /** A build whose list is in the cache and that jnav may not run. */
    @BeforeEach
    void project() throws IOException {
        Path lib = TestBuilds.jarWithSources(Files.createDirectories(dir.resolve("repo")), "lib-1.0",
                Map.of("org/lib/Greeter.java", TestBuilds.GREETER, "META-INF/lib.properties", "greeting=hi\n"));
        Path other = TestBuilds.jar(dir.resolve("repo"), "other-1.0", Map.of("META-INF/lib.properties", "greeting=bye\n"));
        project = dir.resolve("my project");
        TestBuilds.build(project, TestBuilds.mainDep("org.lib:lib:1.0", lib), TestBuilds.mainDep("org.lib:other:1.0", other));
    }

    @AfterEach
    void cleanUp() throws IOException {
        ZipsAccess.closeAll();
        Files.deleteIfExists(MavenConfig.file());
        for (Path p : Trust.list()) if (p.startsWith(dir.toRealPath()) || p.startsWith(dir)) Trust.remove(p);
    }

    // ---- usage ----

    @Test
    void withoutACommandTheUsageGoesToStderr() {
        Result r = jnav();
        assertEquals(2, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("jnav lookup <class or member>"), r.err());
        assertTrue(rejected("lokup", "List").contains("unknown command: lokup"));
    }

    @Test
    void helpOfACommandDoesNotRunIt() {
        for (String[] args : new String[][] {{"help"}, {"--help"}, {"explain-error", "--help"}, {"trust", "-h"}, {"cache", "--help"}}) {
            assertTrue(answer(args).startsWith("jnav " + Main.VERSION + " - "), String.join(" ", args));
        }
        assertEquals("jnav " + Main.VERSION + " (Java " + Runtime.version() + ")\n", answer("version"));
    }

    // ---- answers ----

    /** Without it the next command would be about the whole project, where another version of the library may be shown. */
    @Test
    void theCommandsInAnAnswerForOneModuleNameItsDirectory() throws IOException {
        Path app = dir.resolve("app");
        TestBuilds.buildOf(app, List.of("a", "b"), List.of(), TestBuilds.mainDep("org.lib:lib:1.0", dir.resolve("repo/lib-1.0.jar")));
        String a = Files.createDirectories(app.resolve("a")).toString();
        String shown = " --project \"" + a.replace('\\', '/') + "\"";
        assertTrue(answer("lookup", "org.lib.Greeter.helo", "--project", a).contains("jnav lookup \"org.lib.Greeter\"" + shown));
        assertTrue(answer("source", "org.lib.Greeter", "1", "2", "--project", a).contains("jnav source \"org.lib.Greeter\" 3 "));
        assertTrue(answer("source", "org.lib.Greeter", "1", "2", "--project", a).contains(shown));
        assertFalse(answer("lookup", "org.lib.Greeter.helo", "--project", app.toString()).contains("--project"));
    }

    @Test
    void lookupReadsOptionsInAnyPlaceAndTheQueryFromSeveralWords() {
        String p = project.toString();
        String code = answer("lookup", "--project", p, "new", "Greeter(String)");
        assertTrue(code.startsWith("Constructors of org.lib.Greeter\n"), code);
        assertTrue(answer("lookup", "Greeter.hello", "-p", p).startsWith("Method org.lib.Greeter.hello (2 overloads)"));
        assertTrue(answer("lookup", "java.util.ArrayList", "--project", p).contains("private ones with --all"));
        assertFalse(answer("lookup", "java.util.ArrayList", "--all", "--project", p).contains("private ones with --all"));
        assertTrue(rejected("lookup", "--project", p).contains("jnav lookup <class or member>"));
    }

    @Test
    void sourceTakesLinesAndAnArtifact() {
        String p = project.toString();
        assertTrue(answer("source", "org.lib.Greeter", "2", "4", "--project", p).contains("Lines 2-4 of "));
        String file = answer("source", "META-INF/lib.properties", "--artifact", "other", "--project", p);
        assertTrue(file.contains("greeting=bye") && !file.contains("greeting=hi"), file);
        assertTrue(answer("source", "org.lib.Greeter", "--find", "repeat", "--project", p).contains(" lines contains \"repeat\":"));
        assertTrue(answer("source", "org.lib.Greeter", "1", "3", "--find", "repeat", "--project", p).contains("None of the lines 1-3 contains"));
        rejected("source", "--project", p);
    }

    @Test
    void explainErrorReadsStdinOrAFile() throws IOException {
        String p = project.toString();
        for (Result r : new Result[] {withInput(ERROR, "explain-error", "--project", p), withInput(ERROR, "explain-error", "-", "--project", p),
                jnav("explain-error", Files.writeString(dir.resolve("out.txt"), ERROR).toString(), "--project", p)}) {
            assertEquals(0, r.code(), r.err());
            assertTrue(r.out().contains("has no member 'helo'"), r.out());
        }
        Result missing = jnav("explain-error", dir.resolve("none.txt").toString(), "--project", p);
        assertEquals(1, missing.code());
        assertEquals("", missing.out());
        assertTrue(missing.err().contains("none.txt") && missing.err().contains("jnav.log"), missing.err());
    }

    @Test
    void statusNamesTheBuildAndItsJars() throws IOException {
        Map<String, String> before = TestBuilds.files(project);
        String out = answer("status", "--project", project.toString());
        assertTrue(out.contains("my project") && out.contains("jars: 2"), out);
        answer("lookup", "Greeter", "--project", project.toString());
        assertEquals(before, TestBuilds.files(project), "jnav changed the project");
    }

    // ---- trust ----

    @Test
    void trustIsGivenListedAndTakenBack() throws IOException {
        assertFalse(Trust.isTrusted(project));
        assertTrue(answer("trust", project.toString()).contains("Trusted: "));
        assertTrue(Trust.isTrusted(project));
        assertTrue(answer("trusted").contains("my project"));
        assertTrue(answer("untrust", project.toString()).startsWith("Removed: "));
        assertFalse(Trust.isTrusted(project));
        assertTrue(answer("untrust", project.toString()).startsWith("Not in the list: "));
    }

    /** A misspelled option must not be taken for consent. */
    @Test
    void trustRejectsWhatItDoesNotKnow() throws IOException {
        rejected("trust", project.toString(), "--fodler");
        rejected("trust", project.toString(), dir.toString());
        assertTrue(rejected("trust", dir.resolve("none").toString()).contains("not a directory"));
        rejected("untrust");
        assertFalse(Trust.isTrusted(project));
    }

    // ---- maven ----

    private Path mavenProject() throws IOException {
        Path p = Files.createDirectories(dir.resolve("maven app"));
        Files.writeString(p.resolve("pom.xml"), "<project><artifactId>x</artifactId></project>");
        return p;
    }

    @Test
    void mavenOptionsAreSavedShownAndReset() throws IOException {
        Path p = mavenProject();
        Path settings = Files.writeString(dir.resolve("corp.xml"), "<settings/>");
        Map<String, String> before = TestBuilds.files(p);
        assertTrue(answer("maven", p.toString()).contains("Detected automatically. To change"));

        String out = answer("maven", p.toString(), "--settings", settings.toString(), "--arg", "-Pa", "--arg", "-Pb", "--compile",
                "--plugin-version", "3.6.1", "--env", "CORP_TOKEN=S3cret");
        assertTrue(out.contains("stored in plain text"), out);
        assertFalse(out.contains("S3cret"), out);
        out = answer("maven", p.toString());
        for (String shown : new String[] {"corp.xml", "-Pa -Pb", "3.6.1", "mvn compile allowed", "CORP_TOKEN"}) assertTrue(out.contains(shown), shown + "\n" + out);
        assertFalse(out.contains("S3cret"), out);

        out = answer("maven", p.toString(), "--no-args", "--no-env", "--no-compile");
        assertFalse(out.contains("-Pa") || out.contains("CORP_TOKEN") || out.contains("mvn compile allowed"), out);
        assertTrue(out.contains("corp.xml"), "the other options stay: " + out);
        assertTrue(answer("maven", p.toString(), "--reset").contains("Removed the jnav Maven options"));
        assertFalse(answer("maven", p.toString()).contains("corp.xml"));
        assertEquals(before, TestBuilds.files(p), "jnav changed the project");
        assertTrue(answer("maven", project.toString()).startsWith("No Maven build found in "));
    }

    @Test
    void wrongMavenOptionsAreNotSaved() throws IOException {
        String p = mavenProject().toString();
        assertTrue(rejected("maven", p, "--settings", dir.resolve("none.xml").toString()).contains("no such file"));
        assertTrue(rejected("maven", p, "--global-settings", dir.resolve("none.xml").toString()).contains("no such file"));
        assertTrue(rejected("maven", p, "--home", dir.toString()).contains("not a Maven installation"));
        assertTrue(rejected("maven", p, "--env", "A=1", "--no-env").contains("clear first, then set"));
        assertTrue(rejected("maven", p, "--setings", "x").contains("jnav maven [dir]"));
        assertTrue(rejected("maven", dir.resolve("none").toString()).contains("not a directory"));
        assertFalse(Files.exists(MavenConfig.file()));
    }

    /** stderr is read by agents and kept in logs. */
    @Test
    void aMistypedEnvOptionDoesNotPrintItsValue() throws IOException {
        String p = mavenProject().toString();
        for (String env : new String[] {"1TOKEN=S3cret", "my token=S3cret", "=S3cret", "S3cret", "S3cret+/=="}) {
            assertFalse(rejected("maven", p, "--env", env).contains("S3cret"), env);
        }
        assertTrue(rejected("maven", p, "--env", "1TOKEN=S3cret").contains("is not a name"));
    }

    /** cmd.exe would replace %NAME% in them. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void percentSignsAreRejectedOnWindows() throws IOException {
        assertTrue(rejected("maven", mavenProject().toString(), "--arg", "-Dx=%PATH%").contains("not supported"));
        String err = rejected("maven", mavenProject().toString(), "--arg", "-Djavax.net.ssl.trustStorePassword=S3%cret");
        assertTrue(err.contains("trustStorePassword=***") && !err.contains("cret"), err);
        assertFalse(Files.exists(MavenConfig.file()));
    }

    // ---- cache ----

    @Test
    void cleaningTheCacheKeepsWhatTheLauncherAndMavenUse() throws IOException {
        Path cache = dir.resolve("cache");
        for (String f : new String[] {"classpath/a.json", "decompiled/x/y/A.java", "logs/jnav.log", "cds/jnav.jsa", "maven-ext/ext.jar"}) {
            Files.writeString(Files.createDirectories(cache.resolve(f).getParent()).resolve(cache.resolve(f).getFileName()), "x");
        }
        Main.cleanCache(cache);
        assertEquals(java.util.Set.of("", "cds", "cds/jnav.jsa", "maven-ext", "maven-ext/ext.jar"), TestBuilds.files(cache).keySet());
        Main.cleanCache(cache); // nothing left to delete
        rejected("cache");
        rejected("cache", "clear");
    }
}
