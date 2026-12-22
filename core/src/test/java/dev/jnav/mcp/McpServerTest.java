package dev.jnav.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.jnav.TestBuilds;
import dev.jnav.config.Trust;
import dev.jnav.index.JdkContainer;
import dev.jnav.index.ZipsAccess;
import dev.jnav.source.DecompilerAccess;
import dev.jnav.util.Dirs;
import dev.jnav.util.Log;
import dev.jnav.util.Text;
import dev.jnav.workspace.Workspaces;
import dev.jnav.workspace.WorkspacesAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.time.Duration;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class McpServerTest {
    /** A complete build with one library jar, passed as project_dir. */
    @TempDir
    static Path fixture;
    private static Path project;

    @TempDir
    Path dir;

    @BeforeAll
    static void buildProject() throws IOException {
        Path repo = Files.createDirectories(fixture.resolve("repo"));
        Path lib = TestBuilds.jarWithSources(repo, "lib-1.0", Map.of("org/lib/Greeter.java", TestBuilds.GREETER));
        project = fixture.resolve("project");
        TestBuilds.build(project, TestBuilds.mainDep("org.lib:lib:1.0", lib));
        JdkContainer.get(); // listed once here, not inside the timed calls
    }

    /** The server's output as JSON messages, one per line, as a client reads them. */
    private static class Replies extends OutputStream {
        final BlockingQueue<JsonObject> queue = new LinkedBlockingQueue<>();
        private final Map<Integer, JsonObject> received = new ConcurrentHashMap<>();
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();

        @Override
        public synchronized void write(int b) {
            if (b != '\n') {
                line.write(b);
                return;
            }
            queue.add(JsonParser.parseString(line.toString(StandardCharsets.UTF_8)).getAsJsonObject());
            line.reset();
        }

        /** The reply with this id (also one already returned), waiting up to {@code seconds}; null if none came. */
        JsonObject await(int id, double seconds) throws InterruptedException {
            long deadline = System.nanoTime() + (long) (seconds * 1e9);
            while (!received.containsKey(id)) {
                long left = deadline - System.nanoTime();
                JsonObject m = left <= 0 ? queue.poll() : queue.poll(left, TimeUnit.NANOSECONDS);
                if (m == null) return null;
                if (m.has("id")) received.put(m.get("id").getAsInt(), m);
            }
            return received.get(id);
        }
    }

    private static JsonObject request(int id, String tool, String argumentsJson) {
        JsonObject msg = new JsonObject();
        msg.addProperty("jsonrpc", "2.0");
        msg.addProperty("id", id);
        msg.addProperty("method", "tools/call");
        msg.add("params", params(tool, argumentsJson));
        return msg;
    }

    /** A build Gradle would resolve (trusted, no list in the cache): with {@link WorkspacesAccess} it waits for a latch. */
    private Path resolvingBuild() throws IOException {
        Path a = Files.createDirectories(dir.resolve("resolving"));
        TestBuilds.settingsGradle(a, "");
        Trust.add(a);
        return a;
    }

    private static String lookup(Path projectDir) {
        return "{\"query\": \"Greeter\", \"project_dir\": " + json(projectDir) + "}";
    }

    /** Without it the next call would be about the whole project, where another version of the library may be shown. */
    @Test
    void theCallsInAnAnswerForOneModuleNameItsDirectory() throws IOException {
        Path app = dir.resolve("app");
        TestBuilds.buildOf(app, List.of("a", "b"), List.of(), TestBuilds.mainDep("org.lib:lib:1.0", fixture.resolve("repo/lib-1.0.jar")));
        Path a = Files.createDirectories(app.resolve("a"));
        String shown = ", project_dir=\"" + a.toString().replace('\\', '/') + "\")";
        String query = "{\"query\": \"Greeter.helo\", \"project_dir\": ";
        assertTrue(call("java_lookup", query + json(a) + "}").toString().replace("\\", "").contains(shown));
        assertFalse(call("java_lookup", query + json(app) + "}").toString().contains("project_dir"));
    }

    @Test
    void garbageIsCollectedAfterTheReplyOnceNoCallRuns() throws Exception {
        BlockingQueue<Integer> repliesBeforeCollection = new LinkedBlockingQueue<>();
        AtomicInteger sent = new AtomicInteger();
        Replies replies = new Replies() {
            @Override
            public synchronized void write(int b) {
                super.write(b);
                if (b == '\n') sent.incrementAndGet();
            }
        };
        long[] used = {Long.MAX_VALUE / 4};
        HeapCleanup cleanup = new HeapCleanup(() -> used[0], () -> {
            repliesBeforeCollection.add(sent.get());
            used[0] = 0;
        });
        McpServer server = new McpServer(new PrintStream(replies, true, StandardCharsets.UTF_8), dir, false,
                new Workspaces(false), Duration.ofSeconds(30), Duration.ZERO, cleanup);

        JsonObject withoutId = request(0, "java_lookup", lookup(project));
        withoutId.remove("id"); // not answered
        List<JsonObject> calls = List.of(request(1, "java_lookup", lookup(project)), request(2, "no_such_tool", "{}"), withoutId,
                request(3, "java_lookup", lookup(project)));
        List<Integer> expected = List.of(1, 2, 2, 3);
        for (int i = 0; i < calls.size(); i++) {
            synchronized (cleanup) {
                used[0] = Long.MAX_VALUE / 4;
            }
            server.handle(calls.get(i));
            assertEquals(expected.get(i), repliesBeforeCollection.poll(10, TimeUnit.SECONDS), "call " + i);
        }

        cleanup.callArrived(); // another call runs
        synchronized (cleanup) {
            used[0] = Long.MAX_VALUE / 4;
        }
        server.handle(request(4, "java_lookup", lookup(project)));
        assertTrue(replies.await(4, 10) != null);
        assertEquals(null, repliesBeforeCollection.poll(300, TimeUnit.MILLISECONDS));
        cleanup.callAnswered();
        assertEquals(4, repliesBeforeCollection.poll(10, TimeUnit.SECONDS));
    }

    @Test
    void aCallWaitingForDependencyResolutionDoesNotHoldOtherCalls() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Replies replies = new Replies();
        Path resolving = resolvingBuild();
        try {
            McpServer server = new McpServer(new PrintStream(replies, true, StandardCharsets.UTF_8), dir,
                    WorkspacesAccess.waitingFor(release), Duration.ofSeconds(30));
            server.handle(request(1, "java_lookup", lookup(resolving)));
            server.handle(request(2, "java_lookup", lookup(project)));

            JsonObject second = replies.await(2, 10);
            assertTrue(second != null, "the second call waited for the first one");
            assertTrue(second.toString().contains("public class Greeter"), second.toString());
            assertTrue(replies.await(1, 0) == null, "the first call should still wait for the resolution");

            release.countDown();
            assertTrue(replies.await(1, 10) != null, "no answer to the first call after the resolution");
        } finally {
            release.countDown();
            replies.await(1, 10);
            Trust.remove(resolving);
        }
    }

    @Test
    void timeInTheQueueCountsAgainstTheWaitForDependencyResolution() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Replies replies = new Replies();
        Path resolving = resolvingBuild();
        Duration firstWait = Duration.ofSeconds(2);
        int calls = McpServer.POOL_SIZE + 1;
        Workspaces workspaces = WorkspacesAccess.waitingFor(release);
        try {
            McpServer server = new McpServer(new PrintStream(replies, true, StandardCharsets.UTF_8), dir, workspaces, firstWait);
            long sent = System.nanoTime();
            for (int id = 1; id <= calls; id++) server.handle(request(id, "java_lookup", lookup(resolving)));

            JsonObject last = replies.await(calls, 10);
            double seconds = (System.nanoTime() - sent) / 1e9;
            assertTrue(last != null, "no answer to the last call");
            assertTrue(seconds < 1.5 * firstWait.toSeconds(), "the last call answered after " + seconds + " s");
            String text = last.toString();
            assertTrue(text.contains("results may be incomplete"), text);
            assertTrue(text.contains("still being resolved"), text);
        } finally {
            release.countDown();
            for (int id = 1; id <= calls; id++) replies.await(id, 10);
            workspaces.get(resolving).index(Duration.ofSeconds(10)); // the resolution ends before the temp dir goes
            Trust.remove(resolving);
        }
    }

    @Test
    void aCallGetsWhatIsLeftOfItsBudgetForADecompilation() throws Exception {
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("repo")), "nosrc-1",
                Map.of("org/n/NoSrc.java", "package org.n; public class NoSrc {}"));
        Path p = dir.resolve("p");
        TestBuilds.build(p, TestBuilds.mainDep("org.n:nosrc:1", jar));
        CountDownLatch release = new CountDownLatch(1);
        DecompilerAccess.use((label, top) -> {
            release.await(20, TimeUnit.SECONDS);
            return "class NoSrc {}";
        });
        try {
            McpServer server = server(new ByteArrayOutputStream());
            server.callTool(params("java_lookup", lookup(p))); // the index is ready: only the decompilation waits below
            // arrived long ago: 300 ms of its budget left
            long arrived = System.nanoTime() - McpServer.REQUEST_BUDGET.toNanos() + Duration.ofMillis(300).toNanos();
            long t0 = System.nanoTime();
            String text = text(server.callTool(params("java_source",
                    "{\"name\": \"org.n.NoSrc\", \"project_dir\": " + json(p) + "}"), arrived));
            double took = (System.nanoTime() - t0) / 1e9;
            assertTrue(took < 1.3, "the call took " + took + " s");
            assertTrue(text.contains("its code is being decompiled right now"), text);
        } finally {
            release.countDown();
        }
    }

    @AfterEach
    void closeJars() throws InterruptedException {
        DecompilerAccess.reset();
        ZipsAccess.closeAll();
    }

    private McpServer server(ByteArrayOutputStream bytes) {
        return new McpServer(new PrintStream(bytes, true, StandardCharsets.UTF_8), dir);
    }

    /** Calls a tool the way {@code tools/call} does, without the worker thread. */
    private JsonObject call(String tool, String argumentsJson) {
        return server(new ByteArrayOutputStream()).callTool(params(tool, argumentsJson));
    }

    private static JsonObject params(String tool, String argumentsJson) {
        JsonObject params = new JsonObject();
        params.addProperty("name", tool);
        params.add("arguments", JsonParser.parseString(argumentsJson));
        return params;
    }

    private static boolean isError(JsonObject result) {
        return result.get("isError").getAsBoolean();
    }

    private static String text(JsonObject result) {
        return result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
    }

    /** JSON string of a path, as a client would send it (backslashes escaped on Windows). */
    private static String json(Path p) {
        return new JsonPrimitive(p.toString()).toString();
    }

    @Test
    void badMessagesGetErrorsAndDoNotStopTheServer() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        McpServer s = server(bytes);
        String in = String.join("\n",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":null}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":{\"x\":1}}",
                "not json",
                "42",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"initialize\",\"params\":{\"protocolVersion\":{}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}");
        s.loop(new BufferedReader(new StringReader(in)));
        String out = bytes.toString(StandardCharsets.UTF_8);
        String[] lines = out.strip().split("\n");
        assertEquals(6, lines.length, out);
        assertTrue(lines[0].contains("\"id\":1") && lines[0].contains("-32600"), lines[0]);
        assertTrue(lines[2].contains("-32700"), lines[2]);
        assertTrue(lines[4].contains("\"protocolVersion\":\"2025-11-25\""), lines[4]);
        assertTrue(lines[5].contains("\"id\":4") && lines[5].contains("result"), lines[5]);
    }

    @Test
    void toolsListHasTheThreeToolsWithTheirParameters() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        server(bytes).loop(new BufferedReader(new StringReader("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")));
        JsonArray tools = JsonParser.parseString(bytes.toString(StandardCharsets.UTF_8)).getAsJsonObject()
                .getAsJsonObject("result").getAsJsonArray("tools");

        List<String> names = new ArrayList<>();
        for (JsonElement t : tools) names.add(t.getAsJsonObject().get("name").getAsString());
        assertEquals(List.of("java_lookup", "java_source", "java_explain_error"), names);
        assertEquals(List.of("query", "all_members", "project_dir"), parameters(tools.get(0)));
        assertEquals(List.of("name", "find", "from_line", "to_line", "artifact", "project_dir"), parameters(tools.get(1)));
        assertEquals(List.of("compiler_output", "project_dir"), parameters(tools.get(2)));
        assertEquals("[\"query\"]", tools.get(0).getAsJsonObject().getAsJsonObject("inputSchema").get("required").toString());
    }

    private static List<String> parameters(JsonElement tool) {
        return new ArrayList<>(tool.getAsJsonObject().getAsJsonObject("inputSchema").getAsJsonObject("properties").keySet());
    }

    @Test
    void lookupAnswersWithTheClass() {
        JsonObject r = call("java_lookup", "{\"query\": \"Greeter\", \"project_dir\": " + json(project) + "}");
        assertFalse(isError(r), text(r));
        assertTrue(text(r).startsWith("public class Greeter"), text(r));
        assertTrue(text(r).contains("From: org.lib:lib:1.0"), text(r));
        // hints are MCP calls, not CLI commands
        r = call("java_lookup", "{\"query\": \"Greeter.helo\", \"project_dir\": " + json(project) + "}");
        assertTrue(text(r).contains("Full list: java_lookup(\"org.lib.Greeter\")"), text(r));
    }

    @Test
    void projectDirMayStartWithTheHomeDirectory() throws IOException {
        // user.home of the tests is under target/ (Surefire): a build there is reachable as ~/...
        assumeTrue(Dirs.home().endsWith(Path.of("target", "test-home")), "user.home is not the test home: " + Dirs.home());
        String name = "mcp-tilde"; // one directory for every run: its stored jar list is replaced
        Path lib = TestBuilds.jarWithSources(Files.createDirectories(dir.resolve("repo")), "lib-1.0",
                Map.of("org/lib/Greeter.java", TestBuilds.GREETER));
        TestBuilds.build(Dirs.home().resolve(name), TestBuilds.mainDep("org.lib:lib:1.0", lib));
        JsonObject r = call("java_lookup", "{\"query\": \"Greeter\", \"project_dir\": \"~/" + name + "\"}");
        assertFalse(isError(r), text(r));
        assertTrue(text(r).contains("From: org.lib:lib:1.0"), text(r));
    }

    @Test
    void projectDirOfAModuleAndOfTheTopFolderNameTheirOwnBuilds() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        Path specs = dir.resolve("specs");
        Path one = specs.resolve("repos/one");
        Path module = Files.createDirectories(one.resolve("mod-a"));
        Files.writeString(module.resolve("build.gradle"), "");
        TestBuilds.build(one, TestBuilds.testDep(TestBuilds.TOOL, x));
        TestBuilds.build(specs.resolve("repos/two"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        McpServer server = server(new ByteArrayOutputStream());
        String lookup = "{\"query\": \"org.x.Tool\", \"project_dir\": %s}";

        String top = text(server.callTool(params("java_lookup", lookup.formatted(json(specs)))));
        String mod = text(server.callTool(params("java_lookup", lookup.formatted(json(module)))));
        String topAgain = text(server.callTool(params("java_lookup", lookup.formatted(json(specs)))));

        String expectedTop = "From: org.x:x:1 (build: repos/one, repos/two) [in repos/one: test classpath only: NOT available to main code]\n";
        assertTrue(top.contains(expectedTop), top);
        assertTrue(mod.contains("From: org.x:x:1 (build: one) [test classpath only: NOT available to main code]\n"), mod);
        assertTrue(topAgain.contains(expectedTop), topAgain);
    }

    @Test
    void lookupAcceptsNameInsteadOfQuery() {
        JsonObject r = call("java_lookup", "{\"name\": \"Greeter.hello\", \"project_dir\": " + json(project) + "}");
        assertFalse(isError(r), text(r));
        assertTrue(text(r).startsWith("Method org.lib.Greeter.hello"), text(r));
    }

    @Test
    void lookupWithoutQueryIsAnError() {
        JsonObject r = call("java_lookup", "{}");
        assertTrue(isError(r));
        assertTrue(text(r).startsWith("Missing 'query'."), text(r));
    }

    @Test
    void unknownToolIsAnError() {
        JsonObject r = call("java_decompile", "{\"query\": \"Greeter\"}");
        assertTrue(isError(r));
        assertTrue(text(r).startsWith("Unknown tool: java_decompile."), text(r));
    }

    @Test
    void projectDirThatDoesNotExistIsAnError() {
        JsonObject r = call("java_lookup", "{\"query\": \"Greeter\", \"project_dir\": " + json(dir.resolve("missing")) + "}");
        assertTrue(isError(r));
        assertTrue(text(r).startsWith("project_dir does not exist: "), text(r));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void aProjectDirOnAnotherComputerNeedsTheUsersTrust() throws IOException {
        // opening \\host\share logs in to that host: a tool call must not decide that
        String local = Files.createDirectories(dir.resolve("shared")).toAbsolutePath().toString();
        Path shared = Path.of("\\\\localhost\\" + local.charAt(0) + "$" + local.substring(2));
        assumeTrue(Files.isDirectory(shared), "no access to " + shared);
        String uri = "file://127.0.0.1/share/app";
        for (String there : List.of(shared.toString(), shared.toString().replace('\\', '/'), uri)) {
            JsonObject r = call("java_lookup", "{\"query\": \"TimeUnit\", \"project_dir\": \"" + there.replace("\\", "\\\\") + "\"}");
            assertTrue(isError(r), text(r));
            assertTrue(text(r).contains("network") && text(r).contains("jnav init"), text(r));
        }
        Trust.add(shared);
        try {
            JsonObject r = call("java_lookup", "{\"query\": \"TimeUnit\", \"project_dir\": " + json(shared) + "}");
            assertFalse(isError(r), text(r));
        } finally {
            Trust.remove(shared);
        }
    }

    @Test
    void sourceWithoutNameAnswersWithExamplesAndIsNotAnError() {
        JsonObject r = call("java_source", "{}");
        assertFalse(isError(r));
        assertTrue(text(r).startsWith("Empty name. Examples: java_source("), text(r));
    }

    @Test
    void explainErrorWithoutOutputIsAnErrorThatNamesTheParameter() {
        JsonObject r = call("java_explain_error", "{}");
        assertTrue(isError(r));
        assertTrue(text(r).startsWith("Missing 'compiler_output'."), text(r));
    }

    /** Seen with a real agent: the client had loaded only the names of the tools, and the model guessed the parameter. */
    @Test
    void theMainParameterIsFoundUnderAGuessedName() {
        String output = "\"App.java:3: error: cannot find symbol\\n  symbol:   method helo(String)\\n  location: class org.lib.Greeter\"";
        for (String guessed : List.of("query", "compilerOutput", "compiler-output", "log")) {
            JsonObject r = call("java_explain_error", "{\"" + guessed + "\": " + output + ", \"projectDir\": " + json(project) + "}");
            assertFalse(isError(r), text(r));
            assertTrue(text(r).contains("has no member 'helo'"), guessed + ": " + text(r));
        }
        JsonObject r = call("java_lookup", "{\"class_name\": \"Greeter\", \"projectDir\": " + json(project) + "}");
        assertTrue(text(r).startsWith("public class Greeter"), text(r));
        r = call("java_source", "{\"className\": \"org.lib.Greeter\", \"fromLine\": 1, \"toLine\": 5, \"project_dir\": " + json(project) + "}");
        assertTrue(text(r).contains("Lines 1-5 of "), text(r));
    }

    @Test
    void severalUnknownParametersAreNotGuessed() {
        JsonObject r = call("java_explain_error", "{\"file\": \"App.java\", \"message\": \"cannot find symbol\"}");
        assertTrue(isError(r));
        assertTrue(text(r).startsWith("Missing 'compiler_output'."), text(r));
    }

    /** Whatever name of the parameter a model guesses: an ignored one would show the class and not say why. */
    @Test
    void sourceSearchesForAText() {
        for (String parameter : List.of("find", "pattern", "search", "grep", "text")) {
            String r = text(call("java_source", "{\"name\": \"org.lib.Greeter\", \"" + parameter + "\": \"repeat\", \"project_dir\": "
                    + json(project) + "}"));
            assertTrue(r.contains(" lines contains \"repeat\":") && r.contains(".repeat(times)"), parameter + ": " + r);
        }
        // the only text there is names the class
        String named = text(call("java_source", "{\"search\": \"org.lib.Greeter\", \"project_dir\": " + json(project) + "}"));
        assertTrue(named.contains("public class Greeter") && !named.contains(" contains "), named);
    }

    @Test
    void sourceShowsTheLinesOfAClass() {
        JsonObject r = call("java_source", "{\"name\": \"org.lib.Greeter\", \"from_line\": 1, \"to_line\": 5, \"project_dir\": "
                + json(project) + "}");
        assertFalse(isError(r), text(r));
        assertTrue(text(r).startsWith("org/lib/Greeter.java — source (sources.jar)"), text(r));
        assertTrue(text(r).contains("Lines 1-5 of "), text(r));
        assertTrue(text(r).contains("More: java_source(\"org.lib.Greeter\", from_line=6, "), text(r));
    }

    @Test
    void explainErrorShowsWhatExists() {
        JsonObject r = call("java_explain_error", "{\"compiler_output\": \"App.java:3: error: cannot find symbol\\n"
                + "  symbol:   method helo(String)\\n  location: class org.lib.Greeter\", \"project_dir\": " + json(project) + "}");
        assertFalse(isError(r), text(r));
        assertTrue(text(r).contains("has no member 'helo'"), text(r));
        assertTrue(text(r).contains("All members: java_lookup(\"org.lib.Greeter\")"), text(r));
    }

    /**
     * Lines of the log that contain {@code marker}; the log is shared by all tests, so each test uses its own marker.
     * The current file first: if another thread rotates the log meanwhile, the line is then found in the old one (once).
     */
    private static List<String> logged(String marker) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        for (Path f : List.of(Log.file(), Log.file().resolveSibling("jnav.log.1"))) {
            if (!Files.isRegularFile(f)) continue;
            try (Stream<String> lines = Files.lines(f, StandardCharsets.UTF_8)) {
                lines.filter(l -> l.contains(marker)).forEach(out::add);
            }
        }
        return new ArrayList<>(out);
    }

    private static String marker() {
        return "m" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String onlyLine(List<String> lines) {
        assertEquals(1, lines.size(), String.join("\n", lines));
        return lines.get(0);
    }

    /** The log is where we learn how models get the tools wrong: it has to show what they sent and what they got. */
    @Test
    void aRejectedCallIsLoggedWithTheArgumentNamesAsSentAndTheError() throws IOException {
        String m = marker();
        JsonObject r = call("java_lookup", "{\"queryText\": \"" + m + "\", \"allMembers\": true, \"extra\": 1}");
        assertTrue(isError(r), text(r));

        String line = onlyLine(logged(m));
        assertTrue(line.contains("\"queryText\":\"" + m + "\""), line);
        assertTrue(line.contains("\"allMembers\":true"), line);
        assertTrue(line.contains("-> bad request"), line);
        assertTrue(line.contains("Missing 'query'."), line);
    }

    @Test
    void anAnsweredCallIsLoggedWithTheFirstLineOfTheAnswer() throws IOException {
        String m = marker();
        JsonObject r = call("java_lookup", "{\"query\": \"" + m + "\", \"project_dir\": " + json(project) + "}");
        assertFalse(isError(r), text(r));

        String line = onlyLine(logged(m));
        assertTrue(line.contains("-> ok"), line);
        String firstLine = text(r).lines().findFirst().orElseThrow();
        assertTrue(text(r).lines().count() > 1, text(r));
        assertTrue(line.endsWith(": " + Text.oneLine(firstLine, 120)), line + "\n" + firstLine);
    }

    @Test
    void longArgumentsAreCutInTheLog() throws IOException {
        String m = marker();
        String output = m + "x".repeat(5000);
        call("java_explain_error", "{\"compiler_output\": \"" + output + "\", \"project_dir\": " + json(project) + "}");

        String line = onlyLine(logged(m));
        assertTrue(line.length() < 1500, line.length() + ": " + line);
        assertTrue(line.contains("(" + output.length() + " chars)"), line);
    }

    /** Models send the output of a build as an array of lines too: each is short, all of them are not. */
    @Test
    void manyShortArgumentsAreCutInTheLogToo() throws IOException {
        String m = marker();
        JsonArray lines = new JsonArray();
        lines.add(m);
        for (int i = 0; i < 2000; i++) lines.add("App.java:" + i + ": error: cannot find symbol");
        call("java_explain_error", "{\"compiler_output\": " + lines + ", \"project_dir\": " + json(project) + "}");

        String line = onlyLine(logged(m));
        assertTrue(line.length() < 3000, line.length() + ": " + line.substring(0, 200));
    }

    /** Half a surrogate pair is not valid UTF-8: the log would drop the whole line. */
    @Test
    void anArgumentCutInTheMiddleOfAnEmojiIsStillLogged() throws IOException {
        String m = marker();
        String output = m + "x".repeat(299 - m.length()) + "\uD83D\uDE00" + "y".repeat(100);
        call("java_explain_error", "{\"compiler_output\": \"" + output + "\", \"project_dir\": " + json(project) + "}");

        onlyLine(logged(m));
    }

    /** Broken text is just what the log is for: a character that UTF-8 cannot hold must not cost the line. */
    @Test
    void anArgumentWithHalfACharacterIsStillLogged() throws IOException {
        String m = marker();
        call("java_lookup", "{\"query\": \"" + m + "\\ud83d\", \"project_dir\": " + json(project) + "}");

        assertTrue(onlyLine(logged(m)).contains("-> ok"));
    }

    @Test
    void anInternalErrorIsAnErrorForTheClientAndInTheLog() throws IOException {
        String m = marker();
        McpServer broken = new McpServer(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), dir, null,
                Duration.ofSeconds(1)); // without workspaces every call fails
        JsonObject r = broken.callTool(params("java_lookup\n" + m, "{\"query\": \"Greeter\"}"));
        assertTrue(isError(r), text(r));
        assertTrue(text(r).startsWith("jnav internal error: "), text(r));

        List<String> lines = logged(m); // the error with its stack trace, then the call
        assertEquals(2, lines.size(), String.join("\n", lines));
        assertTrue(lines.get(0).contains("ERROR tool java_lookup " + m + " failed"), lines.get(0));
        assertTrue(lines.get(1).contains("-> internal error"), lines.get(1));
    }

    @Test
    void aLineBreakInTheToolNameDoesNotStartALineOfItsOwnInTheLog() throws IOException {
        String m = marker();
        JsonObject r = call("java_lookup\n" + m, "{}");
        assertTrue(isError(r), text(r));

        String line = onlyLine(logged(m));
        assertTrue(line.contains("tool java_lookup"), line);
    }

    @Test
    void argumentsThatAreNotAnObjectAreLoggedAsSent() throws IOException {
        String m = marker();
        JsonObject params = new JsonObject();
        params.addProperty("name", "java_lookup");
        params.addProperty("arguments", "{\"query\": \"" + m + "\"}"); // a JSON string instead of an object
        JsonObject r = server(new ByteArrayOutputStream()).callTool(params);
        assertTrue(isError(r), text(r));

        String line = onlyLine(logged(m));
        assertTrue(line.contains("-> bad request"), line);
    }

    @Test
    void messagesTheServerRejectsAreLogged() throws IOException {
        String m = marker();
        String in = String.join("\n",
                "not json " + m + "a",
                "[\"" + m + "b\", 1, 2]",
                "\"" + m + "c\"",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":{\"name\":\"" + m + "d\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools\\n" + m + "e\"}",
                "{\"id\":3,\"name\":\"java_lookup\",\"arguments\":{\"query\":\"" + m + "g\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"result\":{\"x\":\"" + m + "h\"}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/" + m + "f\"}");
        server(new ByteArrayOutputStream()).loop(new BufferedReader(new StringReader(in)));

        for (String s : List.of("a", "b", "c", "d", "e", "g")) assertTrue(onlyLine(logged(m + s)).contains(" WARN mcp: "), s);
        // one line for the whole batch, not one per element
        assertTrue(onlyLine(logged(m + "b")).contains("3 elements that are not requests"), logged(m + "b").toString());
        // a notification the server does not know is normal: clients send ones a server may ignore
        assertEquals(List.of(), logged(m + "f"));
        assertEquals(List.of(), logged(m + "h")); // nor is a late answer to a request of the server
    }

    @Test
    void aLongClientInfoIsCutInTheLog() throws IOException {
        String m = marker();
        String in = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"clientInfo\":{\"name\":\"" + m + "x".repeat(100_000) + "\"}}}";
        server(new ByteArrayOutputStream()).loop(new BufferedReader(new StringReader(in)));

        String line = onlyLine(logged(m));
        assertTrue(line.length() < 1500, line.length() + ": " + line.substring(0, 200));
    }

    @Test
    void aLongRejectedLineIsCutInTheLog() throws IOException {
        String m = marker();
        String in = "not json " + m + "x".repeat(100_000);
        server(new ByteArrayOutputStream()).loop(new BufferedReader(new StringReader(in)));

        String line = onlyLine(logged(m));
        assertTrue(line.length() < 1500, line.length() + ": " + line.substring(0, 200));
    }

    private String answer(String message) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        server(bytes).loop(new BufferedReader(new StringReader(message)));
        return bytes.toString(StandardCharsets.UTF_8).strip();
    }

    /** Some clients ask for everything, whatever the server's capabilities say, and give up on an error. */
    @Test
    void theServerHasNoResourcesAndNoPrompts() throws IOException {
        Map<String, String> lists = Map.of("resources/list", "resources", "resources/templates/list", "resourceTemplates", "prompts/list", "prompts");
        for (Map.Entry<String, String> e : lists.entrySet()) {
            assertEquals("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{\"" + e.getValue() + "\":[]}}",
                    answer("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + e.getKey() + "\"}"));
        }
        assertTrue(answer("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/guess\"}").contains("-32601"));
        assertEquals("", answer("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/guess\"}"));
        assertEquals("", answer("{\"jsonrpc\":\"2.0\",\"method\":\"tools/guess\"}"));
    }

    @Test
    void aProjectDirThatIsNoPathIsExplained() {
        JsonObject r = call("java_lookup", "{\"query\": \"Greeter\", \"project_dir\": \"bad\\u0000dir\"}");
        assertTrue(isError(r));
        assertTrue(text(r).startsWith("project_dir is not a valid path: "), text(r));
        r = call("java_lookup", "{\"query\": \"Greeter\", \"project_dir\": \"file:\"}");
        assertTrue(isError(r));
        assertTrue(text(r).startsWith("project_dir is not a directory path or file: URI: "), text(r));
    }

    /** The project may have brought the link: following it would log in to that computer. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void aLinkInTheProjectToAnotherComputerIsNotFollowed() throws IOException {
        String local = Files.createDirectories(dir.resolve("far")).toAbsolutePath().toString();
        Path link = dir.resolve("link");
        try {
            Files.createSymbolicLink(link, Path.of("\\\\localhost\\" + local.charAt(0) + "$" + local.substring(2)));
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "this user may not create links: " + e);
        }
        JsonObject r = call("java_lookup", "{\"query\": \"TimeUnit\", \"project_dir\": " + json(link) + "}");
        assertTrue(isError(r), text(r));
        assertTrue(text(r).startsWith("project_dir is a link to another computer: "), text(r));
    }

    /** Models send numbers and flags as text too. */
    @Test
    void numbersAndFlagsAreReadInTheFormsModelsSend() {
        String source = "{\"name\": \"org.lib.Greeter\", \"from_line\": %s, \"to_line\": %s, \"project_dir\": " + json(project) + "}";
        for (String[] lines : new String[][] {{"2", "4"}, {"\"2\"", "\"4\""}, {"2.0", "4.0"}, {"\" 2 \"", "4"}}) {
            assertTrue(text(call("java_source", source.formatted(lines[0], lines[1]))).contains("Lines 2-4 of "), lines[0]);
        }
        JsonObject ignored = call("java_source", source.formatted("\"first\"", "null"));
        assertFalse(isError(ignored), text(ignored));
        assertTrue(text(ignored).contains("Lines 1-"), text(ignored));

        String all = "{\"query\": \"java.util.ArrayList\", \"all_members\": %s, \"project_dir\": " + json(project) + "}";
        for (String yes : List.of("true", "\"true\"", "\"Yes\"", "1")) {
            assertFalse(text(call("java_lookup", all.formatted(yes))).contains("private ones with all_members=true"), yes);
        }
        for (String no : List.of("false", "\"no\"", "0", "null")) {
            assertTrue(text(call("java_lookup", all.formatted(no))).contains("private ones with all_members=true"), no);
        }
    }
}
