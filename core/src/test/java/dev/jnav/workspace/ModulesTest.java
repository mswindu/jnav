package dev.jnav.workspace;

import dev.jnav.TestBuilds;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.ResolvedBuild;
import dev.jnav.build.ResolvedBuild.Module;
import dev.jnav.index.Container;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which modules the start directory covers, and what is said of their Java releases. */
class ModulesTest {
    @TempDir
    Path dir;

    private static Module module(String folder, Integer release) {
        return new Module(folder, release, false);
    }

    private static Module withoutCode(String folder, Integer release) {
        return new Module(folder, release, true);
    }

    private Path build(String name, Module... modules) throws IOException {
        Path root = dir.resolve(name);
        TestBuilds.buildOfModules(root, List.of(modules), List.of());
        for (Module m : modules) Files.createDirectories(root.resolve(m.folder()));
        return root;
    }

    private static Modules at(Path start) {
        Workspace ws = new Workspace(start, false);
        ws.index(Duration.ofSeconds(30));
        return ws.modules();
    }

    /** As in Kafka: most modules are on 17, the clients on 11. */
    private Path mixed() throws IOException {
        return build("app", withoutCode("", 25), module("clients", 11), module("server", 17), module("streams", 11), module("streams/test", 17),
                withoutCode("connect", null), module("connect/api", 11), module("connect/runtime", 17));
    }

    @Test
    void fromTheRootTheAnswerIsForAllModules() throws IOException {
        Modules m = at(mixed());
        assertFalse(m.narrowed());
        assertEquals("NOT available in modules clients, streams, connect/api (Java 11); available in modules server, streams/test, "
                + "connect/runtime (Java 17). Pass project_dir of the module you are working in to see only its release", m.lacking(16));
        assertEquals("NOT available in modules clients, streams, connect/api (Java 11)", m.lackingShort(16));
        assertEquals("NOT available in Java 11 or 17, which the modules of this project compile for", m.lacking(21));
        assertNull(m.lacking(9));
        assertNull(m.lacking(null));
        assertEquals("11 (modules clients, streams, connect/api), 17 (modules server, streams/test, connect/runtime)", m.releases());
    }

    @Test
    void inAModuleTheAnswerIsForItAlone() throws IOException {
        Path app = mixed();
        assertEquals("NOT available in Java 11, which module streams compiles for", at(app.resolve("streams")).lacking(16));
        assertNull(at(app.resolve("server")).lacking(16));
        Path sources = Files.createDirectories(app.resolve("server/src/main/java/org/x"));
        assertNull(at(sources).lacking(16), "a folder in the module");
        assertTrue(at(sources).narrowed());
    }

    /** A folder of modules, with or without build files of its own. */
    @Test
    void aFolderWithoutCodeStandsForTheModulesInIt() throws IOException {
        assertEquals("11 (module connect/api), 17 (module connect/runtime)", at(mixed().resolve("connect")).releases());
        Path plain = build("plain", module("libs/a", 11), module("libs/b", 17), module("c", 21));
        assertEquals("11 (module libs/a), 17 (module libs/b)", at(plain.resolve("libs")).releases());
    }

    @Test
    void aFolderThatBelongsToNoModuleWithCodeStandsForAll() throws IOException {
        Path app = mixed();
        assertFalse(at(Files.createDirectories(app.resolve("docs"))).narrowed());
        assertFalse(at(Files.createDirectories(app.resolve("connect/docs"))).narrowed());
    }

    @Test
    void manyModulesAreCounted() throws IOException {
        List<Module> modules = new ArrayList<>(List.of(module("old", 8)));
        for (int i = 1; i <= 9; i++) modules.add(module("m" + i, 17));
        assertEquals("8 (module old), 17 (modules m1, m2, m3 +6 more)", at(build("app", modules.toArray(Module[]::new))).releases());
    }

    /** Source files are no build files: the list stays when the first class is written. */
    @Test
    void aModuleCountsAsSoonAsItHasCode() throws IOException {
        Path app = build("app", withoutCode("", 25), module("a", 17), withoutCode("fresh", 11));
        assertEquals("17", at(app).releases());
        assertEquals("NOT available in Java 11, which module fresh compiles for", at(app.resolve("fresh")).lacking(16), "before its first class");
        Files.createDirectories(app.resolve("fresh/src/main/java"));
        assertEquals("11 (module fresh), 17 (module a)", at(app).releases());
    }

    @Test
    void ofANewProjectTheReleaseIsKnown() throws IOException {
        assertEquals("NOT available in Java 17, which this project compiles for", at(build("app", withoutCode("", 17))).lacking(21));
    }

    /** Android, whose SDK decides which classes there are: neighbours on Java 11 say nothing about it. */
    @Test
    void aModuleWithAnUnknownReleaseIsNotSpokenFor() throws IOException {
        Path app = build("app", module("lib", 11), module("ui", null));
        assertEquals("NOT available in module lib (Java 11)", at(app).lacking(16));
        assertEquals("11 (module lib), unknown (module ui)", at(app).releases());
        assertNull(at(app.resolve("ui")).lacking(16));
        assertNull(at(app.resolve("ui")).releases());
        assertNull(at(build("all-unknown", module("ui", null))).lacking(16));
    }

    /** Its POM and the parents say nothing, or one of them was not found: then an old default of Maven applies. */
    @Test
    void aMavenModuleWithAnUnknownReleaseIsJudgedByTheLowestOne() {
        ResolvedBuild list = new ResolvedBuild(dir.toString(), "key", 0, List.of(), List.of(), null, List.of(), 11, null, null, false,
                List.of(module("lib", 11), module("ui", null)), List.of());
        BuildRoot root = new BuildRoot(dir, BuildRoot.Kind.MAVEN);
        assertEquals("NOT available in Java 11, the lowest release that modules of this project compile for",
                Modules.of(dir.resolve("ui"), Map.of(new Workspace.BuildState(root, "app"), list)).lacking(16));
    }

    /** From a folder of modules those in it are the nearest ones that use another version. */
    @Test
    void theDirectoryToPassMayBeInTheFolderAsked() throws IOException {
        Path app = build("app", module("top", 17), module("libs/a", 17), module("libs/b", 17));
        List<Container.Use> uses = List.of(new Container.Use(app.toString(), "app", 0, "compileClasspath", List.of("top", "libs/b")));
        assertEquals(List.of(app.resolve("libs/b"), app.resolve("top")), at(app.resolve("libs")).directories(uses));
        assertEquals(List.of(app.resolve("top")), at(app.resolve("libs/b")).directories(uses), "libs/b itself is the one asked for");
        assertEquals(List.of(app.resolve("top"), app.resolve("libs/b")), at(app).directories(uses));
    }

    @Test
    void buildsAreNamedBeforeModules() throws IOException {
        build("ws/legacy", module("", 11));
        build("ws/app", module("a", 17), module("b", 17));
        Path ws = dir.resolve("ws");
        assertEquals("NOT available in build legacy (Java 11); available in build app (Java 17). "
                + "Pass project_dir of the build you are working in to see only its release", at(ws).lacking(16));
        assertEquals("NOT available in Java 11 or 17, which the builds of this project compile for", at(ws).lacking(21));
        build("ws/zoo", withoutCode("", 21), module("a", 17), module("b", 21));
        assertEquals("NOT available in build legacy (Java 11), build app and module zoo/a (Java 17)", at(ws).lackingShort(21));
        assertEquals("NOT available in Java 11 or 17 or 21, which the modules of this project compile for", at(ws).lackingShort(22), "zoo differs");
    }

    /** Classes added after the JDK that jnav runs on are not found, and that JDK is right for the other modules. */
    @Test
    void theModuleNewerThanTheRunningJdkIsNamed() throws IOException {
        int jdk = Runtime.version().feature();
        Path app = build("app", module("a", 17), module("b", jdk + 1));
        Workspace all = new Workspace(app, false);
        all.index(Duration.ofSeconds(30));
        String note = String.valueOf(all.incompleteNote());
        assertTrue(note.contains("module b compiles for Java " + (jdk + 1) + ", but jnav runs on JDK " + jdk), note);
        Workspace a = new Workspace(app.resolve("a"), false);
        a.index(Duration.ofSeconds(30));
        assertNull(a.incompleteNote());
    }
}
