package dev.jnav.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.jnav.TestBuilds;
import dev.jnav.index.ZipsAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    }

    @AfterEach
    void closeJars() {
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
        assertEquals(List.of("name", "from_line", "to_line", "artifact", "project_dir"), parameters(tools.get(1)));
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
        assertTrue(text(r).contains("java_lookup(\"org.lib.Greeter.hello\")"), text(r));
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
    void sourceWithoutNameAnswersWithExamplesAndIsNotAnError() {
        JsonObject r = call("java_source", "{}");
        assertFalse(isError(r));
        assertTrue(text(r).startsWith("Empty name. Examples: java_source("), text(r));
    }

    @Test
    void explainErrorWithoutOutputListsWhatIsSupportedAndIsNotAnError() {
        JsonObject r = call("java_explain_error", "{}");
        assertFalse(isError(r));
        assertTrue(text(r).startsWith("No supported compile errors found."), text(r));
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
}
