package dev.jnav.build;

import dev.jnav.TestBuilds;
import dev.jnav.build.FakeTool.Rule;
import dev.jnav.config.MavenConfig;
import dev.jnav.config.Trust;
import dev.jnav.util.Dirs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What jnav does when its Maven extension gives no answer and maven-dependency-plugin fails too: stand-ins for sibling
 * modules, {@code mvn compile} only if the user allowed it, the next Maven, the next plugin version. With a fake Maven.
 */
class MavenFallbacksTest {
    @TempDir
    Path dir;

    private static final String ON_APP = "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-dependency-plugin:3.8.1:list "
            + "(default-cli) on project app: ";
    private static final String NO_SIBLING = ON_APP + "Could not resolve dependencies for project t:app:jar:1: "
            + "The following artifacts could not be resolved: t:core:jar:1 (absent): Could not find artifact t:core:jar:1\n";
    private static final String NO_LIBRARY = NO_SIBLING.replace("t:core:jar:1", "x:gone:jar:1");
    private static final String TREE = "t:parent:pom:1\nt:core:jar:1\n\\- x:lib:jar:1:compile\nt:app:jar:1\n\\- t:core:jar:1:compile\n";
    /** jnav's extension is not loaded by this Maven: it exits with 0 and wrote nothing. */
    private static final Rule NO_EXTENSION = Rule.does("jnav.probe.out", 0);

    private Path root;
    private Path work;
    private Path deps;
    private FakeTool maven;
    private Map<String, String> before;

    @BeforeEach
    void project() throws IOException {
        root = Files.createDirectories(dir.resolve("project"));
        work = Files.createDirectories(dir.resolve("work"));
        deps = work.resolve("deps.txt");
        maven = new FakeTool(dir.resolve("fake"));
        Files.writeString(root.resolve("pom.xml"), pom("parent", "<packaging>pom</packaging><modules><module>core</module><module>app</module></modules>"));
        for (String module : List.of("core", "app")) {
            Files.writeString(Files.createDirectories(root.resolve(module)).resolve("pom.xml"), pom(module, ""));
        }
    }

    @AfterEach
    void cleanConfig() throws IOException {
        Files.deleteIfExists(MavenConfig.file());
    }

    private static String pom(String artifact, String body) {
        return "<project><modelVersion>4.0.0</modelVersion><groupId>t</groupId><artifactId>" + artifact + "</artifactId><version>1</version>"
                + body + "</project>";
    }

    /** One line of the plugin's list, with the jar it names. */
    private String list(String name) throws IOException {
        return "The following files have been resolved:\n   x:" + name + ":jar:1:compile:"
                + Files.write(dir.resolve(name + "-1.jar"), new byte[0]) + "\n";
    }

    /** Resolves with the fake set as {@code jnav maven --home}; the project must stay as it was. */
    private ResolvedBuild resolve(String pluginVersion, Boolean compile, Rule... rules) throws IOException {
        MavenConfig.update(root, new MavenConfig.Entry(null, null, dir.resolve("m2").toString(), maven.mavenHome(rules).toString(),
                pluginVersion, null, compile));
        return resolve();
    }

    private ResolvedBuild resolve() throws IOException {
        before = TestBuilds.files(root);
        ResolvedBuild b = MavenResolver.resolve(new BuildRoot(root, BuildRoot.Kind.MAVEN), "test-key", work);
        assertEquals(before, TestBuilds.files(root), "jnav changed the project");
        return b;
    }

    private static List<String> coords(ResolvedBuild b) {
        return b.artifacts().stream().map(Artifact::coords).toList();
    }

    private long callsWith(String text) throws IOException {
        return maven.calls().stream().filter(c -> c.contains(text)).count();
    }

    // ---- sibling modules that are not installed ----

    @Test
    void siblingModulesGetStandInsAndNothingIsBuilt() throws IOException {
        ResolvedBuild b = resolve("3.8.1", null, NO_EXTENSION,
                Rule.writes(":tree", work.resolve("tree.txt"), TREE),
                Rule.writes("maven.repo.local.tail", deps, list("lib")),
                Rule.fails("", NO_SIBLING));
        assertEquals(List.of("x:lib:1"), coords(b));
        assertEquals(List.of(), b.failures());
        assertNull(b.hint());
        assertTrue(b.notes().stream().anyMatch(n -> n.contains("read from the modules' POMs (nothing was built)")), b.notes().toString());
        assertEquals(4, maven.calls().size(), maven.calls().toString()); // extension, list, tree, list with stand-ins
        assertTrue(Files.isRegularFile(work.resolve("reactor-stand-ins/t/core/1/core-1.jar")));
        assertEquals(0, callsWith("compile"), maven.calls().toString());
    }

    @Test
    void withoutTheUsersPermissionNothingIsCompiled() throws IOException {
        ResolvedBuild b = resolve("3.8.1", null, NO_EXTENSION,
                Rule.writes(":tree", work.resolve("tree.txt"), TREE),
                Rule.fails("", NO_SIBLING));
        assertEquals(0, callsWith("compile"), maven.calls().toString());
        assertTrue(b.hint().contains("to allow jnav to compile: jnav maven \"" + root + "\" --compile"), b.hint());
        assertTrue(b.hint().contains("mvn install"), b.hint());
    }

    @Test
    void withPermissionTheModulesAreCompiledWhenStandInsDoNotHelp() throws IOException {
        ResolvedBuild b = resolve("3.8.1", true, NO_EXTENSION,
                Rule.writes(":tree", work.resolve("tree.txt"), TREE),
                Rule.writes("-DskipTests compile", deps, list("lib")),
                Rule.fails("", NO_SIBLING));
        assertEquals(List.of("x:lib:1"), coords(b));
        assertEquals(1, callsWith("-DskipTests compile"), maven.calls().toString());
        assertTrue(b.notes().stream().anyMatch(n -> n.contains("target/ was updated")), b.notes().toString());
        assertNull(b.hint());
    }

    /** A build may be set up to send a report of every run (Develocity): what jnav runs must not. */
    @Test
    void noRunOfMavenPublishesABuildScan() throws IOException {
        resolve("3.8.1", true, NO_EXTENSION,
                Rule.writes(":tree", work.resolve("tree.txt"), TREE),
                Rule.fails("", NO_SIBLING));
        assertEquals(5, maven.calls().size(), maven.calls().toString()); // extension, list, tree, list with stand-ins, compile
        for (String call : maven.calls()) {
            assertTrue(call.contains("-Ddevelocity.enabled=false") && call.contains("-Dgradle.enterprise.enabled=false"), call);
        }
    }

    @Test
    void permissionToCompileIsNotUsedWhenStandInsAreEnough() throws IOException {
        resolve("3.8.1", true, NO_EXTENSION,
                Rule.writes(":tree", work.resolve("tree.txt"), TREE),
                Rule.writes("maven.repo.local.tail", deps, list("lib")),
                Rule.fails("", NO_SIBLING));
        assertEquals(0, callsWith("compile"), maven.calls().toString());
    }

    @Test
    void aFailedCompilationIsReported() throws IOException {
        ResolvedBuild b = resolve("3.8.1", true, NO_EXTENSION,
                Rule.writes(":tree", work.resolve("tree.txt"), TREE),
                Rule.fails("-DskipTests compile", "[ERROR] Failed to execute goal c:compile (default) on project core: Compilation failure: App.java:[1,1]\n"),
                Rule.fails("", NO_SIBLING));
        assertFalse(b.usable());
        assertTrue(b.failures().contains("module core: Compilation failure: App.java:[1,1]"), b.failures().toString());

        b = resolve("3.8.1", true, NO_EXTENSION,
                Rule.writes(":tree", work.resolve("tree.txt"), TREE),
                Rule.fails("", NO_SIBLING));
        assertTrue(b.hint().contains("`mvn compile` was tried and failed"), b.hint());
    }

    @Test
    void aMissingLibraryIsNotTakenForASibling() throws IOException {
        ResolvedBuild b = resolve("3.8.1", true, NO_EXTENSION, Rule.fails("", NO_LIBRARY));
        assertEquals(2, maven.calls().size(), maven.calls().toString()); // no tree, no stand-ins, no compile
        assertTrue(b.failures().get(0).contains("x:gone"), b.failures().toString());
    }

    // ---- a list with gaps ----

    /** Without a failure the list would count as complete and "not found" as final. */
    @Test
    void aMavenThatBreaksOffLeavesAnIncompleteList() throws IOException {
        ResolvedBuild b = resolve("3.8.1", null, NO_EXTENSION,
                new Rule("", Map.of(deps, list("lib")), "java.lang.OutOfMemoryError: Java heap space\n", 1));
        assertEquals(List.of("x:lib:1"), coords(b));
        assertTrue(b.partial(), b.toString());
        assertTrue(b.failures().get(0).contains("OutOfMemoryError"), b.failures().toString());
    }

    // ---- the next Maven ----

    private void ideaMaven(Path home) throws IOException {
        Files.writeString(Files.createDirectories(root.resolve(".idea")).resolve("workspace.xml"), "<project version=\"4\">"
                + "<component name=\"MavenImportPreferences\"><option name=\"generalSettings\"><MavenGeneralSettings>"
                + "<option name=\"customMavenHome\" value=\"" + home + "\"/><option name=\"mavenHomeTypeForPersistence\" value=\"CUSTOM\"/>"
                + "</MavenGeneralSettings></option></component></project>");
    }

    @Test
    void whenTheMavenOfTheIdeDoesNotStartTheWrapperOfTheProjectIsUsed() throws IOException {
        FakeTool broken = new FakeTool(dir.resolve("broken"));
        ideaMaven(broken.mavenHome(Rule.fails("", "Error: JAVA_HOME is not defined correctly.\n")));
        MavenConfig.update(root, new MavenConfig.Entry(null, null, dir.resolve("m2").toString(), null, "3.8.1", null, null));
        maven.script(root.resolve(Dirs.isWindows() ? "mvnw.cmd" : "mvnw"), NO_EXTENSION, Rule.writes("", deps, list("lib")));
        ResolvedBuild b = resolve();
        assertEquals(List.of("x:lib:1"), coords(b));
        assertEquals(1, broken.calls().size(), "a Maven that did not start is not tried again: " + broken.calls());
        assertTrue(b.notes().stream().anyMatch(n -> n.contains("project wrapper mvnw")), b.notes().toString());
    }

    /** A sample inside a project mostly has no wrapper of its own. */
    @Test
    void theWrapperOfATrustedFolderAboveIsUsed() throws IOException {
        MavenConfig.update(root, new MavenConfig.Entry(null, null, dir.resolve("m2").toString(), null, "3.8.1", null, null));
        maven.script(dir.resolve(Dirs.isWindows() ? "mvnw.cmd" : "mvnw"), NO_EXTENSION, Rule.writes("", deps, list("lib")));
        Trust.addEvenIfTooBroad(dir);
        try {
            ResolvedBuild b = resolve();
            assertEquals(List.of("x:lib:1"), coords(b));
            assertEquals(List.of("", "core", "app"), b.projects(), "the plugin does not report the modules, the POMs name them");
        } finally {
            Trust.remove(dir);
        }
    }

    @Test
    void theMavenChosenWithJnavMavenIsNotReplacedByAnother() throws IOException {
        maven.script(root.resolve(Dirs.isWindows() ? "mvnw.cmd" : "mvnw"), Rule.writes("", deps, list("lib")));
        FakeTool chosen = new FakeTool(dir.resolve("chosen"));
        MavenConfig.update(root, new MavenConfig.Entry(null, null, dir.resolve("m2").toString(),
                chosen.mavenHome(Rule.fails("", "Error: JAVA_HOME is not defined correctly.\n")).toString(), "3.8.1", null, null));
        ResolvedBuild b = resolve();
        assertFalse(b.usable());
        assertTrue(b.error().contains("JAVA_HOME is not defined correctly"), b.error());
        assertEquals(List.of(), maven.calls());
    }

    /** Not through resolve(): after these the machine's own Maven would get its turn. */
    @Test
    void theErrorNamesEveryMavenThatDidNotStart() throws IOException {
        Path a = new FakeTool(dir.resolve("a")).mavenHome(Rule.fails("", "no java here\n"));
        Path b = new FakeTool(dir.resolve("b")).mavenHome(Rule.does("", 3));
        Path c = new FakeTool(dir.resolve("c")).mavenHome(Rule.fails("", "the last one\n"));
        MavenResolver.Runner run = new MavenResolver.Runner(root, MavenSetup.detect(root), work, List.of(
                new MavenSetup.Launcher("A", a, MavenSetup.Launcher.Kind.IDEA_CUSTOM),
                new MavenSetup.Launcher("B", b, MavenSetup.Launcher.Kind.IDEA_BUNDLED),
                new MavenSetup.Launcher("C", c, MavenSetup.Launcher.Kind.IDEA_BUNDLED)));
        run.list(List.of(), false, "maven.log");
        assertEquals("could not start A: no java here; B: exit code 3. ", run.notStartedNote());
        assertEquals("C", run.launcherLabel());
    }

    @Test
    void withoutAnyMavenTheErrorSaysWhatToDo() {
        IOException e = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> new MavenResolver.Runner(root, MavenSetup.detect(root), work, List.of()).list(List.of(), false, "maven.log"));
        assertTrue(e.getMessage().contains("Maven not found") && e.getMessage().contains("--home <Maven directory>"), e.getMessage());
    }

    // ---- the version of the plugin ----

    private static final String PLUGIN = "org.apache.maven.plugins:maven-dependency-plugin:";
    private static final String NO_PLUGIN = "[ERROR] Plugin " + PLUGIN + "3.8.1 or one of its dependencies could not be resolved: ";

    @Test
    void thePluginVersionOfTheProjectIsUsedWhenJnavsIsNotAvailableAndIsRemembered() throws IOException {
        Rule[] rules = {NO_EXTENSION, Rule.fails(PLUGIN + "3.8.1", NO_PLUGIN + "Could not find artifact\n"), Rule.writes("", deps, list("lib"))};
        ResolvedBuild b = resolve(null, null, rules);
        assertEquals(List.of("x:lib:1"), coords(b));
        assertTrue(b.notes().stream().anyMatch(n -> n.contains("version chosen by the project/Maven")), b.notes().toString());
        assertEquals(1, callsWith(PLUGIN + "3.8.1"), maven.calls().toString());

        resolve(null, null, rules);
        assertEquals(1, callsWith(PLUGIN + "3.8.1"), "the version that worked is tried first: " + maven.calls());
    }

    /** It is there only because the repository was down; with the network back, jnav's version is the one to use. */
    @Test
    void aVersionTakenBecauseTheNetworkWasDownIsNotRemembered() throws IOException {
        Path local = dir.resolve("m2/org/apache/maven/plugins/maven-dependency-plugin/3.1.2");
        Files.write(Files.createDirectories(local).resolve("maven-dependency-plugin-3.1.2.jar"), new byte[0]);
        String down = "java.net.UnknownHostException: repo.example\n";
        Rule works = Rule.writes(PLUGIN + "3.1.2", deps, list("lib"));
        ResolvedBuild b = resolve(null, null, NO_EXTENSION, works, Rule.fails("", NO_PLUGIN + down));
        assertEquals(List.of("x:lib:1"), coords(b));
        assertTrue(b.notes().stream().anyMatch(n -> n.contains("maven-dependency-plugin 3.1.2")), b.notes().toString());
        assertEquals(List.of("3.8.1", "", "3.1.2"), MavenResolver.pluginVersions(MavenSetup.detect(root), root));
    }

    /** Maven Central is never reachable there, and each resolution would first wait for it. */
    @Test
    void inAClosedNetworkTheVersionOfTheProjectIsRemembered() throws IOException {
        Rule[] rules = {NO_EXTENSION, Rule.fails(PLUGIN + "3.8.1", NO_PLUGIN + "java.net.UnknownHostException: repo.maven.apache.org\n"),
                Rule.writes("", deps, list("lib"))};
        resolve(null, null, rules);
        resolve(null, null, rules);
        assertEquals(1, callsWith(PLUGIN + "3.8.1"), maven.calls().toString());
    }

    @Test
    void theVersionSetByTheUserIsTheOnlyOneTried() throws IOException {
        ResolvedBuild b = resolve("3.6.0", null, NO_EXTENSION, Rule.fails(PLUGIN + "3.6.0", NO_PLUGIN.replace("3.8.1", "3.6.0") + "gone\n"),
                Rule.writes("", deps, list("lib")));
        assertFalse(b.usable());
        assertNotNull(b.error());
        assertEquals(2, maven.calls().size(), maven.calls().toString());
    }
}
