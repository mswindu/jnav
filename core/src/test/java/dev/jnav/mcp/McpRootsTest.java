package dev.jnav.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.jnav.TestBuilds;
import dev.jnav.index.ZipsAccess;
import dev.jnav.workspace.Workspaces;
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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The server asks the client for its roots (MCP {@code roots/list}) and searches there when no directory is pinned. */
class McpRootsTest {
    @TempDir
    static Path fixture;
    /** Builds with one class each: {@code org.a.A}, {@code org.b.B}, {@code org.c.C}. */
    private static Path a;
    private static Path b;
    private static Path c;

    @BeforeAll
    static void builds() throws IOException {
        a = build("a");
        b = build("my app b");
        c = build("c");
    }

    private static Path build(String name) throws IOException {
        String pkg = "org." + name.substring(name.length() - 1);
        String cls = name.substring(name.length() - 1).toUpperCase();
        Path jar = TestBuilds.jarWithSources(Files.createDirectories(fixture.resolve("repo")), "lib-" + pkg,
                Map.of(pkg.replace('.', '/') + "/" + cls + ".java", "package " + pkg + "; public class " + cls + " {}"));
        Path dir = fixture.resolve(name);
        TestBuilds.build(dir, TestBuilds.mainDep(pkg + ":lib:1", jar));
        return dir;
    }

    /** A start directory outside the builds' folder, without a build. */
    @TempDir
    Path elsewhere;

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    /** What the server writes, one JSON message per line: replies to our calls and its own requests. */
    private static final class Client extends OutputStream {
        final BlockingQueue<JsonObject> messages = new LinkedBlockingQueue<>();
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        final McpServer server;
        int nextId = 1;

        Client(Path start, boolean pinned, Duration rootsWait) {
            server = new McpServer(new PrintStream(this, true, StandardCharsets.UTF_8), start, pinned, new Workspaces(false),
                    Duration.ofSeconds(10), rootsWait);
        }

        @Override
        public synchronized void write(int ch) {
            if (ch != '\n') {
                line.write(ch);
                return;
            }
            messages.add(JsonParser.parseString(line.toString(StandardCharsets.UTF_8)).getAsJsonObject());
            line.reset();
        }

        void send(String json) {
            server.handle(JsonParser.parseString(json).getAsJsonObject());
        }

        /** initialize (with or without roots) and the initialized notification. */
        void start(boolean roots, boolean listChanged) throws InterruptedException {
            String caps = roots ? "{\"roots\": {\"listChanged\": " + listChanged + "}}" : "{}";
            send("{\"jsonrpc\": \"2.0\", \"id\": 0, \"method\": \"initialize\", \"params\": {\"protocolVersion\": \"2025-06-18\", "
                    + "\"capabilities\": " + caps + ", \"clientInfo\": {\"name\": \"test\", \"version\": \"1\"}}}");
            assertNotNull(next(5), "initialize result");
            send("{\"jsonrpc\": \"2.0\", \"method\": \"notifications/initialized\"}");
        }

        JsonObject next(double seconds) throws InterruptedException {
            return messages.poll((long) (seconds * 1000), TimeUnit.MILLISECONDS);
        }

        /** The next request the server sends, or null if none within the time. */
        JsonObject request(double seconds) throws InterruptedException {
            long deadline = System.nanoTime() + (long) (seconds * 1e9);
            while (true) {
                long left = deadline - System.nanoTime();
                if (left <= 0) return null;
                JsonObject m = messages.poll(left, TimeUnit.NANOSECONDS);
                if (m == null) return null;
                if (m.has("method")) return m;
            }
        }

        void answerRoots(JsonObject request, Path... dirs) {
            JsonArray roots = new JsonArray();
            for (Path d : dirs) roots.add(root(d.toUri().toString()));
            answer(request, roots);
        }

        void answer(JsonObject request, JsonArray roots) {
            JsonObject result = new JsonObject();
            result.add("roots", roots);
            JsonObject msg = new JsonObject();
            msg.addProperty("jsonrpc", "2.0");
            msg.add("id", request.get("id"));
            msg.add("result", result);
            server.handle(msg);
        }

        /** Starts java_lookup without project_dir; the answer comes later through {@link #text}. */
        int lookup(String query) {
            int id = nextId++;
            send("{\"jsonrpc\": \"2.0\", \"id\": " + id + ", \"method\": \"tools/call\", \"params\": {\"name\": \"java_lookup\", "
                    + "\"arguments\": {\"query\": " + new JsonPrimitive(query) + "}}}");
            return id;
        }

        int lookup(String query, Path projectDir) {
            int id = nextId++;
            send("{\"jsonrpc\": \"2.0\", \"id\": " + id + ", \"method\": \"tools/call\", \"params\": {\"name\": \"java_lookup\", "
                    + "\"arguments\": {\"query\": " + new JsonPrimitive(query) + ", \"project_dir\": "
                    + new JsonPrimitive(projectDir.toString()) + "}}}");
            return id;
        }

        /** Text of the reply to call {@code id}; requests the server sends meanwhile are skipped. */
        String text(int id) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                JsonObject m = messages.poll(100, TimeUnit.MILLISECONDS);
                if (m == null || m.has("method") || !m.has("id") || !m.get("id").isJsonPrimitive()
                        || !m.get("id").getAsJsonPrimitive().isNumber() || m.get("id").getAsInt() != id) continue;
                return m.getAsJsonObject("result").getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            }
            throw new AssertionError("no reply to " + id);
        }
    }

    private static JsonObject root(String uri) {
        JsonObject r = new JsonObject();
        r.addProperty("uri", uri);
        r.addProperty("name", "root");
        return r;
    }

    private static boolean found(String text, String cls) {
        return text.contains("Full name: " + cls);
    }

    private static Duration rootsWait(double seconds) {
        return Duration.ofMillis((long) (seconds * 1000));
    }

    /** The answer must not have come through the timeout: calls that use a root answer long before it. */
    private static final double LONG = 20;

    private static long seconds(long t0) {
        return (System.nanoTime() - t0) / 1_000_000_000L;
    }

    @Test
    void theClientsRootIsSearched() throws Exception {
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req, "roots/list was not requested");
        assertEquals("roots/list", req.get("method").getAsString());
        client.answerRoots(req, b);
        long t0 = System.nanoTime();
        String text = client.text(client.lookup("org.b.B"));
        assertTrue(found(text, "org.b.B"), text);
        assertTrue(seconds(t0) < 10, "waited for the timeout");
    }

    @Test
    void aPinnedDirectoryIsNotReplaced() throws Exception {
        Client client = new Client(a, true, rootsWait(LONG));
        client.start(true, true);
        assertNull(client.request(0.5), "a pinned server must not ask for roots");
        client.send("{\"jsonrpc\": \"2.0\", \"method\": \"notifications/roots/list_changed\"}");
        assertNull(client.request(0.5));
        long t0 = System.nanoTime();
        String text = client.text(client.lookup("org.a.A"));
        assertTrue(found(text, "org.a.A"), text);
        assertTrue(seconds(t0) < 10, "waited for roots");
    }

    @Test
    void aClientWithoutRootsIsNotAskedAndDoesNotWait() throws Exception {
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(false, false);
        long t0 = System.nanoTime();
        String text = client.text(client.lookup("org.a.A"));
        assertTrue(found(text, "org.a.A"), text);
        assertTrue(seconds(t0) < 10, "waited for roots");
        client.send("{\"jsonrpc\": \"2.0\", \"method\": \"notifications/roots/list_changed\"}");
        assertNull(client.request(0.3));
    }

    @Test
    void aCallBeforeTheAnswerWaitsForIt() throws Exception {
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        int id = client.lookup("org.b.B");
        JsonObject early = client.next(0.3);
        assertNull(early, "answered before the roots: " + early);
        client.answerRoots(req, b);
        String text = client.text(id);
        assertTrue(found(text, "org.b.B"), text);
    }

    @Test
    void withoutAnAnswerTheStartDirectoryIsUsedAndOnlyTheFirstCallsWait() throws Exception {
        Client client = new Client(a, false, rootsWait(3));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        String text = client.text(client.lookup("org.a.A"));
        assertTrue(found(text, "org.a.A"), text);
        long t0 = System.nanoTime();
        client.text(client.lookup("org.a.A"));
        assertTrue(System.nanoTime() - t0 < TimeUnit.MILLISECONDS.toNanos(2500), "the second call waited again");

        client.answerRoots(req, b); // a late answer counts for the calls after it (it is read on another thread)
        String later = "";
        for (int i = 0; i < 20 && !found(later, "org.b.B"); i++) {
            Thread.sleep(100);
            later = client.text(client.lookup("org.b.B"));
        }
        assertTrue(found(later, "org.b.B"), later);
    }

    @Test
    void anErrorOrNoRootsKeepTheStartDirectory() throws Exception {
        for (String reply : List.of(
                "{\"jsonrpc\": \"2.0\", \"id\": %s, \"error\": {\"code\": -32601, \"message\": \"Method not found\"}}",
                "{\"jsonrpc\": \"2.0\", \"id\": %s, \"result\": {\"roots\": []}}",
                "{\"jsonrpc\": \"2.0\", \"id\": %s, \"result\": {}}",
                "{\"jsonrpc\": \"2.0\", \"id\": %s, \"result\": {\"roots\": \"x\"}}",
                "{\"jsonrpc\": \"2.0\", \"id\": %s, \"result\": {\"roots\": [{\"uri\": 5}, 7, null]}}",
                "{\"jsonrpc\": \"2.0\", \"id\": %s}")) {
            Client client = new Client(a, false, rootsWait(LONG));
            client.start(true, false);
            JsonObject req = client.request(5);
            assertNotNull(req);
            client.send(reply.formatted(req.get("id")));
            assertNull(client.next(0.2), "the server answered a response: " + reply);
            long t0 = System.nanoTime();
            String text = client.text(client.lookup("org.a.A"));
            assertTrue(found(text, "org.a.A"), reply + ": " + text);
            assertTrue(seconds(t0) < 10, "waited for the timeout: " + reply);
        }
    }

    @Test
    void aStartDirectoryInsideARootIsKept() throws Exception {
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        client.answerRoots(req, fixture); // the start directory is a module of this root
        long t0 = System.nanoTime();
        assertTrue(found(client.text(client.lookup("org.a.A")), "org.a.A"));
        assertTrue(seconds(t0) < 10, "waited for the timeout");
        String other = client.text(client.lookup("org.b.B")); // only the root as a whole has the other builds
        assertFalse(found(other, "org.b.B"), other);
    }

    @Test
    void aRootAboveSeveralBuildsSearchesThemAll() throws Exception {
        Client client = new Client(elsewhere, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        client.answerRoots(req, fixture);
        assertTrue(found(client.text(client.lookup("org.b.B")), "org.b.B"));
        assertTrue(found(client.text(client.lookup("org.c.C")), "org.c.C"));
    }

    @Test
    void rootsThatAreNotDirectoriesAreSkipped() throws Exception {
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        JsonArray roots = new JsonArray();
        roots.add(root("https://example.com/repo"));
        roots.add(root(fixture.resolve("missing").toUri().toString()));
        roots.add(root("not a uri"));
        roots.add(root(b.toUri().toString()));
        client.answer(req, roots);
        String text = client.text(client.lookup("org.b.B"));
        assertTrue(found(text, "org.b.B"), text);
    }

    @Test
    void aRootWithABuildIsPreferredOverOneWithout() throws Exception {
        Path docs = Files.createDirectories(fixture.resolve("docs"));
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        client.answerRoots(req, docs, c);
        String text = client.text(client.lookup("org.c.C"));
        assertTrue(found(text, "org.c.C"), text);
    }

    @Test
    void changedRootsAreAskedForAgainAndUsed() throws Exception {
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(true, true);
        JsonObject first = client.request(5);
        assertNotNull(first);
        client.answerRoots(first, b);
        assertTrue(found(client.text(client.lookup("org.b.B")), "org.b.B"));

        client.send("{\"jsonrpc\": \"2.0\", \"method\": \"notifications/roots/list_changed\"}");
        JsonObject second = client.request(5);
        assertNotNull(second, "roots/list was not requested again");
        assertNotEquals(first.get("id"), second.get("id"));
        client.answerRoots(second, c);
        assertTrue(found(client.text(client.lookup("org.c.C")), "org.c.C"));

        client.answerRoots(first, b); // a late answer to the old request changes nothing
        assertTrue(found(client.text(client.lookup("org.c.C")), "org.c.C"));
    }

    @Test
    void projectDirOfTheCallWinsOverTheRootAndARelativeOneStartsAtIt() throws Exception {
        Client client = new Client(elsewhere, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        client.answerRoots(req, fixture);
        assertTrue(found(client.text(client.lookup("org.a.A", a)), "org.a.A"));
        String rel = client.text(client.lookup("org.c.C", Path.of("c")));
        assertTrue(found(rel, "org.c.C"), rel);
        String notThere = client.text(client.lookup("org.b.B", Path.of("c")));
        assertFalse(found(notThere, "org.b.B"), notThere);
    }

    @Test
    void anAnswerInsideABatchIsRead() throws Exception {
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        String batch = "[{\"jsonrpc\": \"2.0\", \"id\": " + req.get("id") + ", \"result\": {\"roots\": [{\"uri\": "
                + new JsonPrimitive(b.toUri().toString()) + "}]}}]\n";
        client.server.loop(new BufferedReader(new StringReader(batch)));
        String text = client.text(client.lookup("org.b.B"));
        assertTrue(found(text, "org.b.B"), text);
    }

    @Test
    void aRepeatedInitializeKeepsTheRoot() throws Exception {
        Client client = new Client(a, false, rootsWait(0.5));
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        client.answerRoots(req, b);
        assertTrue(found(client.text(client.lookup("org.b.B")), "org.b.B"));
        client.send("{\"jsonrpc\": \"2.0\", \"id\": 99, \"method\": \"initialize\", \"params\": {\"capabilities\": "
                + "{\"roots\": {}}}}");
        Thread.sleep(800);
        String text = client.text(client.lookup("org.b.B"));
        assertTrue(found(text, "org.b.B"), text);
    }

    @Test
    void anAbsoluteProjectDirDoesNotWaitForRootsAndAFileUriIsAccepted() throws Exception {
        Client client = new Client(a, false, rootsWait(LONG));
        client.start(true, false);
        JsonObject req = client.request(5); // answered only at the end
        assertNotNull(req);
        long t0 = System.nanoTime();
        String text = client.text(client.lookup("org.b.B", b));
        assertTrue(found(text, "org.b.B"), text);
        assertTrue(seconds(t0) < 10, "waited for roots");
        int id = client.nextId++;
        client.send("{\"jsonrpc\": \"2.0\", \"id\": " + id + ", \"method\": \"tools/call\", \"params\": {\"name\": "
                + "\"java_lookup\", \"arguments\": {\"query\": \"org.c.C\", \"project_dir\": "
                + new JsonPrimitive(c.toUri().toString()) + "}}}");
        String uri = client.text(id);
        assertTrue(found(uri, "org.c.C"), uri);
        client.answerRoots(req, a); // its warmup must not run after the test
    }


    @Test
    void responsesThatAreNotTheAnswerAreNeverAnswered() throws Exception {
        Client client = new Client(a, false, rootsWait(0.5));
        client.send("{\"jsonrpc\": \"2.0\", \"method\": \"notifications/roots/list_changed\"}"); // before initialize
        client.start(true, false);
        JsonObject req = client.request(5);
        assertNotNull(req);
        String lines = "{\"jsonrpc\": \"2.0\", \"id\": \"other\", \"result\": {}}\n"
                + "{\"jsonrpc\": \"2.0\", \"id\": 5, \"result\": {\"roots\": 1}}\n"
                + "{\"jsonrpc\": \"2.0\", \"id\": null, \"error\": {\"code\": 1, \"message\": \"x\"}}\n"
                + "{\"jsonrpc\": \"2.0\", \"id\": " + req.get("id") + ", \"result\": {\"roots\": [{\"uri\": {}}]}}\n";
        client.server.loop(new BufferedReader(new StringReader(lines)));
        JsonObject m = client.next(0.5);
        assertNull(m, "the server answered a response: " + m);
    }

    @Test
    void listChangedBeforeInitializedIsIgnored() throws Exception {
        Client client = new Client(a, false, rootsWait(0.5));
        client.send("{\"jsonrpc\": \"2.0\", \"id\": 0, \"method\": \"initialize\", \"params\": {\"capabilities\": "
                + "{\"roots\": {\"listChanged\": true}}}}");
        assertNotNull(client.next(5));
        client.send("{\"jsonrpc\": \"2.0\", \"method\": \"notifications/roots/list_changed\"}");
        assertNull(client.request(0.5));
    }

    @Test
    void aSecondInitializedNotificationAsksOnce() throws Exception {
        Client client = new Client(a, false, rootsWait(0.5));
        client.start(true, false);
        assertNotNull(client.request(5));
        client.send("{\"jsonrpc\": \"2.0\", \"method\": \"notifications/initialized\"}");
        assertNull(client.request(0.5));
    }

    // ---- root URIs ----

    @Test
    void fileUrisBecomePaths() {
        assertEquals(b, McpServer.rootDir(b.toUri().toString()));
        assertEquals(b, McpServer.rootDir(b.toUri().toString() + "/"));
        String localhost = b.toUri().toString().replaceFirst("^file:/+", "file://localhost/");
        assertEquals(b, McpServer.rootDir(localhost));
        assertNull(McpServer.rootDir("https://example.com/x"));
        assertNull(McpServer.rootDir("not a uri"));
        assertNull(McpServer.rootDir("file:"));
        // written without encoding by some clients: file:// + the path as it is
        assertEquals(b, McpServer.rootDir("file://" + b));
        assertEquals(b, McpServer.rootDir("file://" + (b.toString().startsWith("/") ? "" : "/") + b));
        assertEquals(b, McpServer.rootDir(b.toUri() + "?x=1#y"));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void vsCodeWindowsUrisBecomePaths() {
        String uri = b.toUri().toString(); // file:///C:/.../my%20app%20b/
        String vscode = "file:///" + Character.toLowerCase(b.toString().charAt(0)) + "%3A" + uri.substring("file:///C:".length());
        assertEquals(b, McpServer.rootDir(vscode));
        assertEquals(b, McpServer.rootDir("file:///" + b.toString().replace('\\', '/').replace(" ", "%20")));
    }
}
