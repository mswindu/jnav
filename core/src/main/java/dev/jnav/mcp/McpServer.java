package dev.jnav.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.jnav.Main;
import dev.jnav.index.JdkContainer;
import dev.jnav.ops.ExplainError;
import dev.jnav.ops.Lookup;
import dev.jnav.ops.SourceOp;
import dev.jnav.ops.Style;
import dev.jnav.util.Deadline;
import dev.jnav.util.Dirs;
import dev.jnav.util.Log;
import dev.jnav.workspace.Workspace;
import dev.jnav.workspace.Workspaces;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MCP server over stdio (newline-delimited JSON-RPC). Uses only the tools part of the protocol,
 * so it works with simple clients. Tool results are plain text meant for a model to read.
 */
public final class McpServer {
    private static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    /**
     * MCP clients often time out a call after about 60 s: waiting for dependency resolution plus a
     * decompilation (at most {@link dev.jnav.source.Decompiler#TIMEOUT_SECONDS}) must stay below that.
     */
    private static final Duration FIRST_WAIT = Duration.ofSeconds(30);
    /**
     * Time from the arrival of a call to its answer: {@link #FIRST_WAIT} plus one decompilation
     * ({@link dev.jnav.source.Decompiler#TIMEOUT_SECONDS}). Waits inside a call take what is left of it
     * ({@link Deadline}), so time in the queue or a second decompilation cannot push the answer past the client's limit.
     */
    static final Duration REQUEST_BUDGET = FIRST_WAIT.plusSeconds(dev.jnav.source.Decompiler.TIMEOUT_SECONDS);
    /** Tool calls run at the same time: clients call read-only tools in parallel, and most of a call is waiting. */
    static final int POOL_SIZE = 4;

    static final String INSTRUCTIONS = "jnav shows the real code of the Java libraries (jar dependencies, including internal "
            + "company libraries) and JDK classes used by this project, in the exact versions on the project's classpath. "
            + "Use java_lookup before writing code that calls a library API instead of guessing; use java_explain_error "
            + "when compilation fails on library classes.";

    private final PrintStream out;
    private final Path defaultDir;
    private final Workspaces workspaces;
    private final Duration firstWait;
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    private final ExecutorService worker = Executors.newFixedThreadPool(POOL_SIZE, r -> {
        Thread t = new Thread(r, "jnav-tools");
        t.setDaemon(true); // a call still waiting must not keep the server alive after stdin closed
        return t;
    });

    McpServer(PrintStream out, Path defaultDir) {
        this(out, defaultDir, new Workspaces(false), FIRST_WAIT);
    }

    /** Tests: workspaces without real build tools, a shorter wait for dependency resolution. */
    McpServer(PrintStream out, Path defaultDir, Workspaces workspaces, Duration firstWait) {
        this.out = out;
        this.defaultDir = defaultDir;
        this.workspaces = workspaces;
        this.firstWait = firstWait;
    }

    public static void runStdio(Path defaultDir) throws IOException {
        PrintStream protocol = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
        System.setOut(System.err); // only the protocol may use stdout
        Log.info("mcp server started, dir " + defaultDir);
        McpServer s = new McpServer(protocol, defaultDir);
        s.loop(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
    }

    void loop(BufferedReader in) throws IOException {
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) continue;
            JsonElement el;
            try {
                el = JsonParser.parseString(line);
            } catch (JsonParseException e) {
                sendError(JsonNull.INSTANCE, -32700, "Parse error");
                continue;
            }
            if (el.isJsonArray()) {
                for (JsonElement e : el.getAsJsonArray()) if (e.isJsonObject()) safeHandle(e.getAsJsonObject());
            } else if (el.isJsonObject()) {
                safeHandle(el.getAsJsonObject());
            } else {
                sendError(JsonNull.INSTANCE, -32600, "Invalid Request");
            }
        }
        Log.info("mcp server: stdin closed, exiting");
    }

    /** One bad message must never stop the server. */
    void safeHandle(JsonObject msg) {
        try {
            handle(msg);
        } catch (RuntimeException e) {
            Log.error("bad message: " + msg, e);
            JsonElement id = msg.get("id");
            if (id != null && !id.isJsonNull()) sendError(id, -32600, "Invalid Request: " + e.getMessage());
        }
    }

    void handle(JsonObject msg) {
        JsonElement m = msg.get("method");
        JsonElement id = msg.get("id");
        if (m == null) return; // a response to a server request: we send none
        if (!m.isJsonPrimitive() || !m.getAsJsonPrimitive().isString()) {
            if (id != null && !id.isJsonNull()) sendError(id, -32600, "Invalid Request: 'method' must be a string");
            return;
        }
        String method = m.getAsString();
        JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
        switch (method) {
            case "initialize" -> {
                reply(id, initializeResult(params));
                warmup();
            }
            case "ping" -> reply(id, new JsonObject());
            case "tools/list" -> reply(id, toolsList());
            case "tools/call" -> {
                long arrived = System.nanoTime();
                worker.execute(() -> reply(id, callTool(params, arrived)));
            }
            case "resources/list" -> reply(id, single("resources", new JsonArray()));
            case "resources/templates/list" -> reply(id, single("resourceTemplates", new JsonArray()));
            case "prompts/list" -> reply(id, single("prompts", new JsonArray()));
            default -> {
                if (id != null && !method.startsWith("notifications/")) sendError(id, -32601, "Method not found: " + method);
            }
        }
    }

    private JsonObject initializeResult(JsonObject params) {
        String requested = str(params, "protocolVersion");
        if (requested == null) requested = VERSIONS.get(0);
        JsonObject r = new JsonObject();
        r.addProperty("protocolVersion", VERSIONS.contains(requested) ? requested : VERSIONS.get(0));
        JsonObject caps = new JsonObject();
        JsonObject tools = new JsonObject();
        tools.addProperty("listChanged", false);
        caps.add("tools", tools);
        r.add("capabilities", caps);
        JsonObject info = new JsonObject();
        info.addProperty("name", "jnav");
        info.addProperty("version", Main.VERSION);
        r.add("serverInfo", info);
        r.addProperty("instructions", INSTRUCTIONS);
        return r;
    }

    /** Starts dependency resolution and JDK listing right away, so the first tool call waits less. */
    private void warmup() {
        Thread t = new Thread(() -> {
            try {
                JdkContainer.get();
                workspaces.get(defaultDir).start();
            } catch (Throwable e) {
                Log.error("warmup failed", e);
            }
        }, "jnav-warmup");
        t.setDaemon(true);
        t.start();
    }

    // ---- tools ----

    private JsonObject toolsList() {
        JsonArray tools = new JsonArray();
        tools.add(tool("java_lookup",
                "Look up a class or method of the project's Java dependencies (jar libraries, including internal company "
                        + "libraries) or the JDK, in the exact version the project uses, and show its real API or code. "
                        + "Call it BEFORE writing code that uses a library class, and whenever you are unsure which methods exist, "
                        + "what parameters they take or what a method does. Do not guess library APIs.\n"
                        + "Query examples: \"RestClient\", \"RestClient.Builder\", \"RestClient.Builder.baseUrl\", "
                        + "\"org.springframework.web.client.RestClient\", \"ObjectMapper.readValue(String, Class)\", \"new ObjectMapper\".\n"
                        + "Result: for a class, its methods and fields; for a method or field, its source code (decompiled if the library has no sources).",
                prop("query", "string", "Class or member name; simple or full names, with or without parameter types."),
                prop("all_members", "boolean", "Also list private and package-private members. Default false."),
                prop("project_dir", "string", "Project or workspace directory. Default: the current directory.")));
        tools.add(tool("java_source",
                "Read the source code of a dependency or JDK class by line numbers, or read resource files inside dependency jars "
                        + "(for example META-INF/spring/*.imports, META-INF/services/*, *.properties, *.xml). Use it when java_lookup "
                        + "did not show enough context.",
                prop("name", "string", "Class name (same forms as java_lookup) or resource path; '*' wildcards are allowed in paths."),
                prop("from_line", "integer", "First line to show. Default 1."),
                prop("to_line", "integer", "Last line to show. At most 400 lines per call."),
                prop("artifact", "string", "For resources: only jars whose name contains this text, e.g. \"spring-boot-autoconfigure\"."),
                prop("project_dir", "string", "Project or workspace directory. Default: the current directory.")));
        tools.add(tool("java_explain_error",
                "Explain Java compile errors about library classes. Pass the compiler output (javac, Gradle or Maven) after a failed "
                        + "build. For errors like 'cannot find symbol', 'cannot be applied to given types', 'no suitable method found', "
                        + "'package does not exist' it shows what really exists in the library: similar methods with correct signatures, "
                        + "overloads, the right import.",
                prop("compiler_output", "string", "The error output of the build, including the 'symbol:' and 'location:' lines."),
                prop("project_dir", "string", "Project or workspace directory. Default: the current directory.")));
        return single("tools", tools);
    }

    private static JsonObject tool(String name, String description, JsonObject... props) {
        JsonObject t = new JsonObject();
        t.addProperty("name", name);
        t.addProperty("description", description);
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        JsonArray required = new JsonArray();
        for (JsonObject p : props) {
            String pn = p.remove("__name").getAsString();
            properties.add(pn, p);
        }
        required.add(firstName(name));
        schema.add("properties", properties);
        schema.add("required", required);
        t.add("inputSchema", schema);
        JsonObject ann = new JsonObject();
        ann.addProperty("readOnlyHint", true);
        ann.addProperty("openWorldHint", false);
        t.add("annotations", ann);
        return t;
    }

    private static String firstName(String tool) {
        return switch (tool) {
            case "java_lookup" -> "query";
            case "java_source" -> "name";
            default -> "compiler_output";
        };
    }

    private static JsonObject prop(String name, String type, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("__name", name);
        p.addProperty("type", type);
        p.addProperty("description", description);
        return p;
    }

    JsonObject callTool(JsonObject params) {
        return callTool(params, System.nanoTime());
    }

    /** @param arrived {@link System#nanoTime} when the call arrived: the time it waited in the queue counts */
    JsonObject callTool(JsonObject params, long arrived) {
        String name = str(params, "name");
        JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject() ? params.getAsJsonObject("arguments") : new JsonObject();
        String text;
        boolean isError = false;
        long t0 = System.currentTimeMillis();
        try {
            text = Deadline.call(arrived + REQUEST_BUDGET.toNanos(), () -> runTool(name, args, arrived));
        } catch (BadRequest e) {
            text = e.getMessage();
            isError = true;
        } catch (Throwable e) {
            Log.error("tool " + name + " failed", e);
            text = "jnav internal error: " + e + ". Details: " + Log.file();
            isError = true;
        }
        text = Lookup.cap(text);
        Log.info("tool " + name + " " + args + " -> " + text.length() + " chars in " + (System.currentTimeMillis() - t0)
                + " ms after " + (System.nanoTime() - arrived) / 1_000_000 + " ms since arrival");
        JsonObject r = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject c = new JsonObject();
        c.addProperty("type", "text");
        c.addProperty("text", text);
        content.add(c);
        r.add("content", content);
        r.addProperty("isError", isError);
        return r;
    }

    private String runTool(String name, JsonObject args, long arrived) {
        String pd = str(args, "project_dir");
        Path dir = pd == null ? defaultDir : Dirs.userPath(pd);
        if (!Files.isDirectory(dir)) throw new BadRequest("project_dir does not exist: " + dir);
        Workspace ws = workspaces.get(dir);
        // what is left of the wait after the queue and the discovery of the builds
        Duration firstWait = this.firstWait.minusNanos(System.nanoTime() - arrived);
        if (firstWait.isNegative()) firstWait = Duration.ZERO;
        return switch (name == null ? "" : name) {
            case "java_lookup" -> {
                String q = first(args, "query", "name", "class", "symbol");
                if (q == null) throw new BadRequest("Missing 'query'. Example: {\"query\": \"RestClient.Builder.baseUrl\"}");
                yield Lookup.run(ws.index(firstWait), ws, q, bool(args, "all_members"), Style.MCP);
            }
            case "java_source" -> {
                String n = first(args, "name", "class", "query", "path");
                yield SourceOp.run(ws.index(firstWait), ws, n, integer(args, "from_line"), integer(args, "to_line"),
                        str(args, "artifact"), Style.MCP);
            }
            case "java_explain_error" -> {
                String o = first(args, "compiler_output", "output", "error", "text");
                yield ExplainError.run(ws.index(firstWait), ws, o, Style.MCP);
            }
            default -> throw new BadRequest("Unknown tool: " + name + ". Tools: java_lookup, java_source, java_explain_error.");
        };
    }

    /** A tool call with wrong arguments: the message is the answer, marked as an error. */
    private static final class BadRequest extends RuntimeException {
        BadRequest(String message) {
            super(message);
        }
    }

    // ---- helpers ----

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        if (e == null || e.isJsonNull()) return null;
        String s = e.isJsonPrimitive() ? e.getAsString() : e.toString();
        return s.isBlank() ? null : s;
    }

    private static String first(JsonObject o, String... keys) {
        for (String k : keys) {
            String v = str(o, k);
            if (v != null) return v;
        }
        return null;
    }

    private static boolean bool(JsonObject o, String k) {
        String v = str(o, k);
        return v != null && (v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("yes"));
    }

    private static Integer integer(JsonObject o, String k) {
        String v = str(o, k);
        if (v == null) return null;
        try {
            return (int) Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static JsonObject single(String key, JsonElement value) {
        JsonObject o = new JsonObject();
        o.add(key, value);
        return o;
    }

    private void reply(JsonElement id, JsonObject result) {
        if (id == null) return;
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.add("id", id);
        o.add("result", result);
        send(o);
    }

    private void sendError(JsonElement id, int code, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.add("id", id == null ? JsonNull.INSTANCE : id);
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.add("message", new JsonPrimitive(message));
        o.add("error", err);
        send(o);
    }

    private synchronized void send(JsonObject o) {
        out.print(gson.toJson(o));
        out.print('\n');
        out.flush();
    }
}
