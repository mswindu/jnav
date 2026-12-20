package dev.jnav.ops;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.build.ResolvedBuild;
import dev.jnav.config.Trust;
import dev.jnav.index.ZipsAccess;
import dev.jnav.util.Dirs;
import dev.jnav.workspace.Workspaces;
import dev.jnav.workspace.WorkspacesAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The JSON lines {@code jnav init} reads from the core, with a fake build tool. */
class InitOpsTest {
    private static final WorkspacesAccess.FakeTool MUST_NOT_RUN = (root, key) -> {
        throw new IOException("the build tool must not run");
    };

    @TempDir
    Path dir;

    /** The trusted list is one file for the whole test run. */
    @AfterEach
    void cleanUp() throws IOException {
        ZipsAccess.closeAll();
        Path own = dir.toRealPath();
        for (Path p : Trust.list()) {
            if (p.startsWith(own)) Trust.remove(p);
        }
    }

    private Path build(String name) throws IOException {
        Path d = Files.createDirectories(dir.resolve(name));
        TestBuilds.settingsGradle(d, "");
        return d;
    }

    private Artifact jar(String name, Map<String, String> files) throws IOException {
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), name, files);
        return TestBuilds.mainDep("org.t:" + name + ":1", jar);
    }

    private static ResolvedBuild list(Path root, String key, List<String> failures, String error, Artifact... artifacts) {
        return new ResolvedBuild(root.toString(), key, System.currentTimeMillis(), List.of(artifacts), failures, error,
                List.of(), null, null);
    }

    private static List<JsonObject> warm(WorkspacesAccess.FakeTool tool, List<Path> trust, Path... dirs) {
        List<JsonObject> events = Collections.synchronizedList(new ArrayList<>());
        Workspaces workspaces = WorkspacesAccess.with(tool);
        InitOps.warm(workspaces, List.of(dirs), trust, line -> events.add(JsonParser.parseString(line).getAsJsonObject()));
        assertTrue(events.get(events.size() - 1).get("done").getAsBoolean(), events.toString());
        return events;
    }

    private static String text(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    /** How each build ended. The start of a tool that ends at once may go unnoticed, so it is left out. */
    private static List<String> results(List<JsonObject> events) {
        return events.stream().filter(e -> e.has("status") && !text(e, "status").equals("resolving")).map(e -> text(e, "build") + " " + text(e, "status")).toList();
    }

    private static JsonObject last(List<JsonObject> events) {
        return events.stream().filter(e -> e.has("status")).reduce((a, b) -> b).orElseThrow();
    }

    private static JsonObject check(List<JsonObject> events) {
        return events.stream().filter(e -> e.has("check")).findFirst().orElseThrow().getAsJsonObject("check");
    }

    @Test
    void probeListsBuildsAndTrustsNothing() throws IOException {
        Path one = build("работа/one");
        Path two = build("работа/two");
        Trust.add(one);
        List<Path> before = Trust.list();

        List<String> lines = InitOps.probe(List.of(dir.resolve("работа"), Files.createDirectories(dir.resolve("empty"))))
                .lines().toList();

        assertEquals(3, lines.size()); // one per directory, then the trusted directories that are too broad
        JsonObject work = JsonParser.parseString(lines.get(0)).getAsJsonObject();
        assertEquals(null, text(work, "tooBroad"));
        List<JsonObject> builds = new ArrayList<>();
        work.getAsJsonArray("builds").forEach(b -> builds.add(b.getAsJsonObject()));
        assertEquals(List.of(one.toString(), two.toString()), builds.stream().map(b -> text(b, "root")).toList());
        assertEquals("Gradle", text(builds.get(0), "tool"));
        assertTrue(builds.get(0).get("trusted").getAsBoolean());
        assertFalse(builds.get(1).get("trusted").getAsBoolean());
        assertEquals(0, JsonParser.parseString(lines.get(1)).getAsJsonObject().getAsJsonArray("builds").size());
        assertEquals(before, Trust.list());
    }

    @Test
    void probeTellsWhichBuildsAreResolvedWithoutRunningThem() throws IOException {
        Path work = dir.resolve("work");
        TestBuilds.build(work.resolve("a-ready"));
        TestBuilds.partialBuild(work.resolve("b-gaps"), "configuration x: no network");
        build("work/c-new");
        TestBuilds.build(work.resolve("d-changed"));
        TestBuilds.settingsGradle(work.resolve("d-changed"), "rootProject.name = 'changed'");

        JsonObject o = JsonParser.parseString(InitOps.probe(List.of(work)).lines().findFirst().orElseThrow()).getAsJsonObject();

        List<String> lists = new ArrayList<>();
        o.getAsJsonArray("builds").forEach(b -> lists.add(text(b.getAsJsonObject(), "list")));
        assertEquals(Arrays.asList("ready", "gaps", null, null), lists);
    }

    @Test
    void probeNamesTrustedDirectoriesThatAreTooBroad() throws IOException {
        Path home = Files.createDirectories(Dirs.home()); // under target/, see core/pom.xml
        Trust.addEvenIfTooBroad(home);
        try {
            String last = InitOps.probe(List.of(dir)).lines().reduce((a, b) -> b).orElseThrow();
            JsonObject broad = JsonParser.parseString(last).getAsJsonObject().getAsJsonArray("broadTrust").get(0).getAsJsonObject();
            assertEquals(home.toRealPath().toString(), text(broad, "path"));
            assertEquals("it is your home directory", text(broad, "reason"));
        } finally {
            Trust.remove(home);
        }
    }

    @Test
    void probeOfATooBroadFolderLooksOnlyForAFewProjects() throws IOException {
        Path home = Files.createDirectories(Dirs.home()); // under target/, see core/pom.xml
        List<Path> made = new ArrayList<>();
        try {
            for (int i = 10; i < 25; i++) made.add(TestBuilds.settingsGradle(home.resolve("init-ops-" + i), "").getParent());

            JsonObject o = JsonParser.parseString(InitOps.probe(List.of(home)).lines().findFirst().orElseThrow()).getAsJsonObject();

            assertTrue(text(o, "tooBroad") != null, o.toString());
            assertEquals(10, o.getAsJsonArray("builds").size());
        } finally {
            for (Path p : made) {
                Files.delete(p.resolve("settings.gradle"));
                Files.delete(p);
            }
        }
    }

    @Test
    void eachBuildIsReportedOnceItsListIsThere() throws IOException {
        Path work = dir.resolve("work");
        TestBuilds.build(work.resolve("cached"), jar("c", Map.of("a.txt", "")));
        Path slow = build("work/slow");
        Artifact dep = jar("s", Map.of("a.txt", ""));

        List<JsonObject> events = warm((root, key) -> list(root, key, List.of(), null, dep), List.of(slow), work);

        assertEquals(slow.toRealPath().toString(), text(events.get(0), "trusted"));
        assertEquals(List.of("cached ready", "slow ready"), results(events));
        assertEquals(1, last(events).get("jars").getAsInt());
        assertEquals(0, last(events).get("sources").getAsInt());
        assertEquals("Gradle", text(last(events), "tool"));
    }

    @Test
    void anUntrustedBuildIsReportedAndNotRun() throws IOException {
        List<JsonObject> events = warm(MUST_NOT_RUN, List.of(), build("u"));
        assertEquals(List.of("u untrusted"), results(events));
    }

    @Test
    void aBuildWhoseToolFailsHasTheReason() throws IOException {
        Path f = build("f");
        List<JsonObject> events = warm((root, key) -> list(root, key, List.of(), "no network"), List.of(f), f);
        assertEquals("failed", text(last(events), "status"));
        assertTrue(text(last(events), "message").contains("no network"), last(events).toString());
    }

    @Test
    void theAdviceComesApartFromTheReason() throws IOException {
        Path f = build("f");
        WorkspacesAccess.FakeTool noAccess = (root, key) -> new ResolvedBuild(root.toString(), key, System.currentTimeMillis(),
                List.of(), List.of(), "[ERROR] Plugin x or one of...", List.of(), null, "credentials are missing");
        JsonObject e = last(warm(noAccess, List.of(f), f));
        assertEquals("Gradle failed", text(e, "message"));
        assertEquals("credentials are missing", text(e, "advice"));
    }

    @Test
    void aListWithGapsIsIncompleteAndAnEmptyOneIsAFailure() throws IOException {
        Path gaps = build("gaps");
        Artifact dep = jar("g", Map.of("a.txt", ""));
        List<String> failures = List.of("configuration x: Could not resolve org.y:y:1", "configuration z: no");
        JsonObject e = last(warm((root, key) -> list(root, key, failures, null, dep), List.of(gaps), gaps));
        assertEquals("incomplete", text(e, "status"));
        assertTrue(text(e, "message").contains("Could not resolve org.y:y:1"), e.toString());

        Path none = build("none");
        e = last(warm((root, key) -> list(root, key, failures, null), List.of(none), none));
        assertEquals("failed", text(e, "status"));
    }

    @Test
    void anOldListKeptAfterAFailureIsAFailure() throws IOException {
        Path b = dir.resolve("old");
        TestBuilds.build(b, jar("o", Map.of("a.txt", "")));
        TestBuilds.settingsGradle(b, "rootProject.name = 'changed'");
        JsonObject e = last(warm((root, key) -> list(root, key, List.of(), "boom"), List.of(b), b));
        assertEquals("failed", text(e, "status"));
        assertTrue(text(e, "message").contains("boom") && text(e, "message").contains("previous list"), e.toString());
        assertEquals(1, e.get("jars").getAsInt());
    }

    @Test
    void anOldListOfAnUntrustedBuildIsReportedAsUntrusted() throws IOException {
        Path b = dir.resolve("old");
        TestBuilds.build(b, jar("o", Map.of("a.txt", "")));
        TestBuilds.settingsGradle(b, "rootProject.name = 'changed'");
        JsonObject e = last(warm(MUST_NOT_RUN, List.of(), b));
        assertEquals("untrusted", text(e, "status"));
        assertEquals(1, e.get("jars").getAsInt());
    }

    @Test
    void aListWithGapsIsResolvedAgainNotServedFromTheCache() throws IOException {
        Path b = build("vpn");
        Artifact dep = jar("v", Map.of("a.txt", ""));
        warm((root, key) -> list(root, key, List.of("configuration x: no network"), null, dep), List.of(b), b);
        // the user turned the VPN on and ran jnav init again
        assertEquals(List.of("vpn ready"), results(warm((root, key) -> list(root, key, List.of(), null, dep), List.of(), b)));
        assertEquals(List.of("vpn ready"), results(warm(MUST_NOT_RUN, List.of(), b)));
    }

    @Test
    void reportsThatTheBuildToolRunsAndWaitsForIt() throws Exception {
        Path s = build("s");
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        Workspaces workspaces = WorkspacesAccess.with((root, key) -> {
            running.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return list(root, key, List.of(), null);
        });
        Thread t = new Thread(() -> InitOps.warm(workspaces, List.of(s), List.of(s), lines::add));
        try {
            t.start();
            assertTrue(running.await(10, TimeUnit.SECONDS));
            t.join(1_500);
            assertTrue(t.isAlive());
            assertEquals(1, lines.stream().filter(l -> l.contains("\"resolving\"")).count(), lines.toString());
            assertTrue(lines.stream().noneMatch(l -> l.contains("\"done\"") || l.contains("ready")), lines.toString());
        } finally {
            release.countDown();
            t.join(10_000);
        }
        assertTrue(lines.get(lines.size() - 1).contains("\"done\""), lines.toString());
    }

    @Test
    void theCheckPrefersAPopularClassInTheOrderOfTheList() throws IOException {
        Path b = build("b");
        Artifact slf4j = jar("slf4j", Map.of("org/slf4j/Logger.java", "package org.slf4j; public interface Logger {}"));
        Artifact jackson = jar("jackson", Map.of("com/fasterxml/jackson/databind/ObjectMapper.java",
                "package com.fasterxml.jackson.databind; public class ObjectMapper {}"));
        JsonObject c = check(warm((root, key) -> list(root, key, List.of(), null, slf4j, jackson), List.of(b), b));
        assertEquals("com.fasterxml.jackson.databind.ObjectMapper", text(c, "query"));
        assertEquals("org.t:jackson:1", text(c, "from"));
        assertEquals(b.toString(), text(c, "dir"));
    }

    @Test
    void otherwiseTheFirstPublicTopLevelClassOfTheFirstJarThatHasOne() throws IOException {
        Path b = build("b");
        Artifact empty = jar("empty", Map.of("a.txt", ""));
        Artifact lib = jar("lib", Map.of(
                "org/l/Hidden.java", "package org.l; class Hidden {}",
                "org/l/Zed.java", "package org.l; public class Zed { public static class Alpha {} }"));
        JsonObject c = check(warm((root, key) -> list(root, key, List.of(), null, empty, lib), List.of(b), b));
        assertEquals("org.l.Zed", text(c, "query"));
        assertEquals("org.t:lib:1", text(c, "from"));
    }

    @Test
    void withoutDependenciesTheCheckIsAJdkClass() throws IOException {
        Path b = build("b");
        JsonObject c = check(warm((root, key) -> list(root, key, List.of(), null), List.of(b), b));
        assertEquals("java.util.List", text(c, "query"));
        assertEquals(null, text(c, "from"));
    }

    @Test
    void aDirectoryThatMayNotBeTrustedDoesNotStopTheOthers() throws IOException {
        Path ok = build("ok");
        Path temp = Path.of(System.getProperty("java.io.tmpdir"));
        List<JsonObject> events = warm((root, key) -> list(root, key, List.of(), null), List.of(temp, ok), ok);
        assertTrue(text(events.get(0), "error").contains(temp.toRealPath().toString()), events.toString());
        assertEquals(List.of("ok ready"), results(events));
        assertFalse(Trust.isTrusted(temp));
    }

    @Test
    void aJarThatDoesNotExistIsAGap() throws IOException {
        Path b = build("local");
        Artifact gone = TestBuilds.localJar("libs/gone.jar", b.resolve("libs/gone.jar"));
        Artifact agent = new Artifact("tools/agent.jar", b.resolve("tools/agent.jar").toString(), null, Artifact.OTHER, "agent", true);
        JsonObject e = last(warm((root, key) -> list(root, key, List.of(), null, jar("l", Map.of("a.txt", "")), gone, agent), List.of(b), b));
        assertEquals("incomplete", text(e, "status"));
        assertTrue(text(e, "message").contains("libs/gone.jar"), e.toString());
        assertEquals(1, e.get("jars").getAsInt());

        JsonObject o = JsonParser.parseString(InitOps.probe(List.of(b)).lines().findFirst().orElseThrow()).getAsJsonObject();
        JsonObject probed = o.getAsJsonArray("builds").get(0).getAsJsonObject();
        assertEquals("ready", text(probed, "list")); // resolving again would not help
        assertEquals("[\"libs/gone.jar\"]", probed.get("missingJars").toString());
    }
}
