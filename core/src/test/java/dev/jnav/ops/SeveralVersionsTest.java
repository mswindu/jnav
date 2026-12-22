package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.build.ResolvedBuild.Module;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ZipsAccess;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One build whose modules use different versions of a library. */
class SeveralVersionsTest {
    @TempDir
    static Path repo;
    private static Path lib1;
    private static Path lib2;
    private static Path tool3;
    private static Path base1;
    private static Path base2;
    private static Path kid;

    @TempDir
    Path dir;
    private Path app;

    @BeforeAll
    static void jars() throws IOException {
        lib1 = TestBuilds.jarWithSources(repo, "lib-1", Map.of("org/lib/Shop.java", """
                package org.lib;
                public class Shop {
                    public String one() { return "old"; }
                    public String buy(String what) { return "old"; }
                }
                """, "org/lib/Gone.java", "package org.lib; public class Gone { public void old() {} }"));
        lib2 = TestBuilds.jarWithSources(repo, "lib-2", Map.of("org/lib/Shop.java", """
                package org.lib;
                public class Shop {
                    public String one() { return "new"; }
                    public String buy(String what) { return "new"; }
                    public String buy(String what, int times) { return "new"; }
                    public String two() { return "new"; }
                }
                """));
        tool3 = TestBuilds.jar(repo, "lib-3", Map.of("org/lib/Shop.java", "package org.lib; public class Shop { public void three() {} }"));
        String kidSource = "package org.kid; public class Kid extends org.base.Base { public void own() {} }";
        String base = "package org.base; public class Base { public void both() {} %s }";
        base1 = TestBuilds.jar(repo, "base-1", Map.of("org/base/Base.java", base.formatted("")));
        base2 = TestBuilds.jar(repo, "base-2", Map.of("org/base/Base.java", base.formatted("public void inTwo() {}")));
        // compiled together with a supertype of its own jar name, which is then left out
        Path both = TestBuilds.jar(repo, "kid-with-base", Map.of("org/kid/Kid.java", kidSource, "org/base/Base.java", base.formatted("")));
        kid = TestBuilds.without(both, "kid-1", "org/base/Base.class");
    }

    /** Modules a, b with version 1; c with version 2; d with neither; version 3 runs only in the build. */
    @BeforeEach
    void build() throws IOException {
        app = dir.resolve("app");
        List<Module> modules = List.of(new Module("a", 17, false), new Module("b", 17, false), new Module("c", 17, false), new Module("d", 17, false));
        TestBuilds.buildOfModules(app, modules, List.of(),
                TestBuilds.usedBy("org.lib:lib:1", lib1, 0, 1), TestBuilds.usedBy("org.lib:lib:2", lib2, 2),
                new Artifact("org.lib:lib:3", tool3.toString(), null, Artifact.OTHER, "annotationProcessor", false, List.of()),
                TestBuilds.mainDep("org.kid:kid:1", kid),
                TestBuilds.usedBy("org.base:base:1", base1, 0, 1), TestBuilds.usedBy("org.base:base:2", base2, 2));
        for (Module m : modules) Files.createDirectories(app.resolve(m.folder()));
    }

    /** Windows does not delete an open jar. */
    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private static String lookup(Path start, String query) {
        Workspace ws = new Workspace(start, false);
        ClassIndex ix = ws.index(Duration.ofSeconds(30));
        return Lookup.run(ix, ws, query, false, Style.CLI);
    }

    private static String source(Path start, String name, Integer from, String find) {
        Workspace ws = new Workspace(start, false);
        ClassIndex ix = ws.index(Duration.ofSeconds(30));
        return SourceOp.run(ix, ws, name, from, null, find, null, Style.MCP);
    }

    @Test
    void theNoteNamesTheModulesOfEachVersion() {
        String out = lookup(app, "org.lib.Shop");
        assertTrue(out.contains("NOTE: the modules of this project use different versions of this library. "
                + "Shown: org.lib:lib:1, used by modules a, b. Other: org.lib:lib:2, used by module c.\n"
                + "If your code is in one of those, pass project_dir with its directory: " + app.resolve("c") + "\n"), out);
        assertTrue(out.contains("Also in: org.lib:lib:3 (build: app) [") && out.contains("annotationProcessor"), "a tool is no other version: " + out);
    }

    @Test
    void theVersionOfTheModuleIsShownWithoutANote() {
        String a = lookup(app.resolve("a"), "org.lib.Shop.one");
        assertTrue(a.contains("From: org.lib:lib:1 ") && a.contains("\"old\""), a);
        assertFalse(a.contains("NOTE"), a);
        String c = lookup(app.resolve("c"), "org.lib.Shop.one");
        assertTrue(c.contains("From: org.lib:lib:2 ") && c.contains("\"new\""), c);
        assertFalse(c.contains("NOTE"), c);
    }

    @Test
    void theVersionOfMostModulesIsShownForTheWholeProject() throws IOException {
        Path other = dir.resolve("other");
        TestBuilds.buildOfModules(other, List.of(new Module("a", 17, false), new Module("b", 17, false), new Module("c", 17, false)), List.of(),
                TestBuilds.usedBy("org.lib:lib:1", lib1, 0), TestBuilds.usedBy("org.lib:lib:2", lib2, 1, 2));
        String out = lookup(other, "org.lib.Shop");
        assertTrue(out.contains("From: org.lib:lib:2 "), out);
    }

    @Test
    void aModuleWithoutTheLibraryIsToldWhoUsesIt() {
        String out = lookup(app.resolve("d"), "org.lib.Shop");
        assertTrue(out.contains("NOTE: this library is not used in module d, other modules use different versions of it. "
                + "Shown: org.lib:lib:1, used by modules a, b. Other: org.lib:lib:2, used by module c.\n"), out);
    }

    @Test
    void aMemberOfAnotherVersionIsNotCalledMissing() {
        String out = lookup(app, "org.lib.Shop.two");
        assertTrue(out.contains("org.lib.Shop (org.lib:lib:1 (build: app)) has no member 'two', neither declared nor inherited.\n"
                + "Another version in this project has it: org.lib:lib:2, used by module c.\n"
                + "If your code is there, pass project_dir with its directory: " + app.resolve("c") + "\n"), out);
        String nowhere = lookup(app, "org.lib.Shop.zzz");
        assertTrue(nowhere.contains("The other versions in this project do not have it either: org.lib:lib:2.\n"), nowhere);
    }

    @Test
    void anOverloadOfAnotherVersionIsNamed() {
        String out = lookup(app, "org.lib.Shop.buy(String, int)");
        assertTrue(out.contains("No overload with parameters (String, int).\n"
                + "Another version in this project has such an overload: org.lib:lib:2, used by module c.\n"), out);
        assertTrue(lookup(app, "org.lib.Shop.buy(int)").contains("do not have such an overload either: org.lib:lib:2."), out);
    }

    /** A test or a benchmark of the module may see a newer version than its main code. */
    @Test
    void aMemberThatOnlyTestsSeeIsNotCalledMissing() throws IOException {
        Path tested = dir.resolve("tested");
        TestBuilds.buildOfModules(tested, List.of(new Module("a", 17, false), new Module("c", 17, false)), List.of(),
                TestBuilds.usedBy("org.lib:lib:1", lib1, 0), TestBuilds.usedBy("org.lib:lib:2", lib2, 1),
                new Artifact("org.lib:lib:3", tool3.toString(), null, Artifact.TEST_COMPILE, "testCompileClasspath", false, List.of()));
        String out = lookup(tested, "org.lib.Shop.three");
        assertTrue(out.contains("Another version in this project has it: org.lib:lib:3 (build: tested) [test classpath only: NOT available to main code].\n"), out);
        assertTrue(lookup(tested, "org.lib.Shop.zzz").contains("do not have it either: org.lib:lib:2; org.lib:lib:3.\n"));
    }

    /** The module with another version of the library has other versions of the rest too: they have nothing to do with it. */
    @Test
    void onlyTheLibraryThatMakesTheDifferenceIsNamed() throws IOException {
        Path both = dir.resolve("both");
        Path kid2 = TestBuilds.jar(dir, "kid-2", Map.of("org/kid/Kid.java",
                "package org.kid; public class Kid extends org.base.Base { public void inKid() {} }", "org/base/Base.java",
                "package org.base; public class Base {}"));
        TestBuilds.buildOfModules(both, List.of(new Module("a", 17, false), new Module("c", 17, false)), List.of(),
                TestBuilds.usedBy("org.kid:kid:1", kid, 0), TestBuilds.usedBy("org.kid:kid:2", TestBuilds.without(kid2, "kid-two", "org/base/Base.class"), 1),
                TestBuilds.usedBy("org.base:base:1", base1, 0), TestBuilds.usedBy("org.base:base:2", base2, 1));
        String out = lookup(both, "org.kid.Kid.inKid");
        assertTrue(out.contains("Another version in this project has it: org.kid:kid:2, used by module c.\n"), out);
        assertTrue(lookup(both, "org.kid.Kid.zzz").contains("do not have it either: org.kid:kid:2.\n"));
    }

    /** The class has one version, its superclass is of a library with two. */
    @Test
    void membersAreInheritedFromTheVersionOfTheModule() {
        String out = lookup(app, "org.kid.Kid.inTwo");
        assertTrue(out.contains("has no member 'inTwo'"), out);
        assertTrue(out.contains("Another version in this project has it: org.base:base:2, used by module c.\n"), out);
        String c = lookup(app.resolve("c"), "org.kid.Kid.inTwo");
        assertTrue(c.contains("Declared in org.base.Base (inherited by org.kid.Kid).\nFrom: org.base:base:2 "), c);
        assertTrue(lookup(app.resolve("a"), "org.kid.Kid.inTwo").contains("has no member 'inTwo'"));
    }

    /** Found in a version that the module does not use: an import of it would not compile there. */
    @Test
    void aClassThatTheVersionOfTheModuleLacksIsMarked() {
        String out = lookup(app.resolve("c"), "org.lib.Gone");
        assertTrue(out.contains("From: org.lib:lib:1 (build: app), not in org.lib:lib:2, which is used in module c\n"), out);
        assertTrue(out.contains("Other: org.lib:lib:2, used by module c, without this class."), out);
        assertFalse(out.contains("project_dir"), "module c is the one asked for: " + out);
        assertTrue(lookup(app, "org.lib.Gone").contains("Other: org.lib:lib:2, used by module c, without this class."));
    }

    /** Only the class asked for is missing there, not the one it inherits from, and not the library. */
    @Test
    void whatTheVersionOfTheModuleHasIsNotMarked() throws IOException {
        Path p = dir.resolve("p");
        Path one = TestBuilds.jar(dir, "in-1", Map.of("org/in/Base.java", "package org.in; public class Base { public void inBase() {} }",
                "org/in/Gone.java", "package org.in; public class Gone extends Base {}"));
        Path two = TestBuilds.jar(dir, "in-2", Map.of("org/in/Base.java", "package org.in; public class Base { public void inBase() {} }"));
        TestBuilds.buildOfModules(p, List.of(new Module("a", 17, false), new Module("c", 17, false)), List.of(),
                TestBuilds.usedBy("org.in:in:1", one, 0), TestBuilds.usedBy("org.in:in:2", two, 1));
        Path c = Files.createDirectories(p.resolve("c"));
        assertTrue(lookup(c, "org.in.Gone").contains("not in org.in:in:2"));
        for (String query : List.of("org.in.Gone.inBase", "org.in:in:1", "org.in")) {
            assertFalse(lookup(c, query).contains("not in org.in:in:2"), query + ": " + lookup(c, query));
        }
    }

    /** 3 versions x 200 modules x 5000 classes took 20 s, longer than an agent waits. */
    @Test
    void aLargePackageOfManyModulesIsListedInTime() throws IOException {
        Map<String, String> classes = new HashMap<>();
        for (int i = 0; i < 5_000; i++) classes.put("org/big/C" + i + ".class", "not read");
        List<Module> modules = new ArrayList<>();
        for (int i = 0; i < 400; i++) modules.add(new Module("module" + i, 17, false));
        Integer[][] users = new Integer[3][];
        for (int v = 0; v < 3; v++) users[v] = IntStream.range(v * 130, v * 130 + 130).boxed().toArray(Integer[]::new);
        Path big = dir.resolve("big");
        TestBuilds.buildOfModules(big, modules, List.of(), TestBuilds.usedBy("org.big:big:1", TestBuilds.jar(dir, "big-1", classes), users[0]),
                TestBuilds.usedBy("org.big:big:2", TestBuilds.jar(dir, "big-2", classes), users[1]),
                TestBuilds.usedBy("org.big:big:3", TestBuilds.jar(dir, "big-3", classes), users[2]));
        Workspace ws = new Workspace(big, false);
        ClassIndex ix = ws.index(Duration.ofSeconds(30));
        String out = assertTimeoutPreemptively(Duration.ofSeconds(4), () -> Lookup.run(ix, ws, "org.big", false, Style.CLI));
        assertTrue(out.startsWith("Package org.big"), out);
    }

    @Test
    void aSourceFileIsOfOneVersionToo() {
        String note = "NOTE: the modules of this project use different versions of this library.";
        assertTrue(source(app, "org.lib.Shop", null, null).startsWith(note));
        assertFalse(source(app, "org.lib.Shop", 2, null).contains(note), "said with the first lines");
        String none = source(app, "org.lib.Shop", null, "two()");
        assertTrue(none.contains(note) && none.contains("None of the "), none);
        String c = source(app.resolve("c"), "org.lib.Shop", null, null);
        assertTrue(c.contains("\"new\"") && !c.contains("NOTE"), c);
    }

    @Test
    void aLibraryIsShownInTheVersionOfTheModule() {
        String out = lookup(app, "org.lib:lib");
        assertTrue(out.contains("Library org.lib:lib:1 (build: app)\nOther versions in this workspace: org.lib:lib:2, used by module c; org.lib:lib:3 (build: app) ["), out);
        assertTrue(lookup(app.resolve("c"), "org.lib:lib").contains("Library org.lib:lib:2 (build: app)\n"));
        assertTrue(lookup(app.resolve("c"), "org.base").contains("From: org.base:base:2 "));
    }

    @Test
    void aLibraryThatTheModuleDoesNotUseIsMarked() {
        String out = lookup(app.resolve("d"), "org.lib:lib:2");
        assertTrue(out.contains("Library org.lib:lib:2 (build: app)\nNot used in module d; used by module c.\n"), out);
        assertFalse(lookup(app.resolve("c"), "org.lib:lib").contains("Not used"));
        assertFalse(lookup(app, "org.lib:lib").contains("Not used"));
        assertFalse(lookup(app.resolve("d"), "org.kid:kid").contains("Not used"), "nobody knows who uses it");
    }

    /** Its version has no Gone, and an import of it would not compile. */
    @Test
    void aPackageIsListedAsInTheVersionOfTheModule() {
        String c = lookup(app.resolve("c"), "org.lib");
        assertTrue(c.contains("From: org.lib:lib:2 (build: app)\n1 class ") && !c.contains("Gone"), c);
        String all = lookup(app, "org.lib");
        assertTrue(all.contains("Gone") && all.contains("Shop"), all);
        Path d = app.resolve("d");
        assertTrue(lookup(d, "org.lib").contains("Gone"), "nothing to choose by: " + lookup(d, "org.lib"));
    }

    /** As lz4 did: the old name of the library, used by one module, must not answer for the module with the new one. */
    @Test
    void aClassThatMovedToAnotherLibraryIsThatOfTheModule() throws IOException {
        Path p = dir.resolve("moved");
        Path before = TestBuilds.jar(dir, "lz-1", Map.of("org/lz/Lz.java", "package org.lz; public class Lz { public void old() {} }"));
        Path after = TestBuilds.jar(dir, "lz-java-1", Map.of("org/lz/Lz.java", "package org.lz; public class Lz { public void fresh() {} }"));
        TestBuilds.buildOfModules(p, List.of(new Module("a", 17, false), new Module("c", 17, false)), List.of(),
                TestBuilds.usedBy("net.old:lz:1", before, 0), TestBuilds.usedBy("org.lz:lz-java:1", after, 1));
        Path c = Files.createDirectories(p.resolve("c"));
        String out = lookup(c, "org.lz.Lz.fresh");
        assertTrue(out.contains("org.lz:lz-java:1") && !out.contains("has no member"), out);
        assertTrue(lookup(p, "org.lz.Lz").contains("From: net.old:lz:1 "), "the first one on the classpath");
    }

    /** Kafka tests its upgrades with 27 versions of its own clients. */
    @Test
    void allVersionsAreSearchedHoweverManyThereAre() throws IOException {
        int count = 30;
        List<Module> modules = new ArrayList<>();
        Artifact[] versions = new Artifact[count];
        for (int i = 0; i < count; i++) {
            modules.add(new Module("m" + i, 17, false));
            String member = i == count - 1 ? "public void last() {}" : "";
            versions[i] = TestBuilds.usedBy("org.many:many:" + i, TestBuilds.jar(dir, "many-" + i,
                    Map.of("org/many/Many.java", "package org.many; public class Many { %s }".formatted(member))), i);
        }
        Path p = dir.resolve("many");
        TestBuilds.buildOfModules(p, modules, List.of(), versions);
        String out = lookup(p, "org.many.Many.last");
        assertTrue(out.contains("Another version in this project has it: org.many:many:29, used by module m29.\n"), out);
        assertTrue(lookup(p, "org.many.Many.zzz").contains("The other versions in this project do not have it either: "));
    }

    /** A list of an older jnav, or one that Maven's own plugin made. */
    @Test
    void withoutKnownModulesNobodyIsSentToTheSameDirectory() throws IOException {
        Path old = dir.resolve("old");
        TestBuilds.build(old, TestBuilds.mainDep("org.lib:lib:1", lib1), TestBuilds.mainDep("org.lib:lib:2", lib2));
        String out = lookup(old, "org.lib.Shop");
        assertTrue(out.contains("NOTE: the modules of this project use different versions of this library. "
                + "Shown: org.lib:lib:1 (build: old). Other: org.lib:lib:2 (build: old).\n"), out);
        assertFalse(out.contains("project_dir"), out);
        String two = lookup(old, "org.lib.Shop.two");
        assertTrue(two.contains("Another version in this project has it: org.lib:lib:2 (build: old).\n") && !two.contains("project_dir"), two);
    }

    @Test
    void hintsOfAModuleKeepItsDirectory() {
        Style st = Style.MCP.in(app.resolve("c"));
        String c = app.resolve("c").toString().replace('\\', '/');
        assertEquals("java_source(\"X\", from_line=1, to_line=2, project_dir=\"" + c + "\")", st.source("X", 1, 2));
        assertEquals("java_source(\"X\", find=\"a\", from_line=3, project_dir=\"" + c + "\")", st.search("X", "a", 3, null, null));
        assertEquals("jnav lookup \"X\" --project \"" + c + "\"", Style.CLI.in(app.resolve("c")).lookup("X"));
    }

    @Test
    void theCheckOfInitExpectsTheVersionThatALookupShows() throws IOException {
        Path p = dir.resolve("checked");
        Map<String, String> both = Map.of("org/both/Both.java", "package org.both; public class Both {}");
        TestBuilds.buildOfModules(p, List.of(new Module("a", 17, false), new Module("c", 17, false)), List.of(),
                TestBuilds.usedBy("org.both:both:1", TestBuilds.jar(dir, "both-1", both), 0),
                TestBuilds.usedBy("org.both:both:2", TestBuilds.jar(dir, "both-2", both), 1));
        Path c = Files.createDirectories(p.resolve("c"));
        Workspace ws = new Workspace(c, false);
        InitOps.Check check = InitOps.check(c, ws, ws.index(Duration.ofSeconds(30)));
        assertEquals("org.both:both:2", check.from());
        assertTrue(lookup(c, check.query()).contains("From: " + check.from()), check.toString());
    }
}
