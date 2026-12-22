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
import dev.jnav.config.Trust;
import dev.jnav.index.JdkContainer;
import dev.jnav.ops.ExplainError;
import dev.jnav.ops.Lookup;
import dev.jnav.ops.SourceOp;
import dev.jnav.ops.Style;
import dev.jnav.util.Deadline;
import dev.jnav.util.Dirs;
import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;
import dev.jnav.util.Text;
import dev.jnav.workspace.Workspace;
import dev.jnav.workspace.Workspaces;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MCP server over stdio (newline-delimited JSON-RPC). Needs only the tools part of the protocol, so it works with
 * simple clients; asks clients that support roots for their project folder. Tool results are plain text for a model.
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

    private static final Set<String> OTHER_PARAMETERS = Set.of("project_dir", "all_members", "artifact", "from_line", "to_line", "find");

    static final String INSTRUCTIONS = "jnav shows the real code of the Java libraries (jar dependencies, including internal "
            + "company libraries) and JDK classes used by this project, in the exact versions on the project's classpath. "
            + "Use java_lookup before writing code that calls a library API instead of guessing. When compilation fails on "
            + "library classes, call java_explain_error with the compiler output first: one call covers all the errors.";

    /**
     * How long calls wait for the client's answer to {@code roots/list}, counted from {@code initialize}: once, not per
     * call. A client that declares roots but never answers costs the first calls this, later ones nothing.
     */
    static final Duration ROOTS_WAIT = Duration.ofSeconds(2);
    private static final String ROOTS_ID = "jnav-roots-";

    private final PrintStream out;
    private final HeapCleanup heapCleanup;
    /** Where the server was started, or the directory pinned with --project / JNAV_PROJECT_DIR. */
    private final Path startDir;
    /** The start directory was given explicitly: the client's roots do not replace it. */
    private final boolean pinned;
    private final Workspaces workspaces;
    private final Duration firstWait;
    private final Duration rootsWait;
    /** Directory of calls without project_dir: the start directory, or the client's root once it answered. */
    private volatile CompletableFuture<Path> defaultDir;
    private volatile boolean clientRoots;
    /** All folders the client named: a call may ask for any of them. */
    private volatile List<Path> rootDirs = List.of();
    private volatile boolean initialized;
    /** Id of the last roots/list request; only its answer counts. */
    private volatile String rootsRequest;
    private final AtomicInteger rootsRequests = new AtomicInteger();
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    private final ExecutorService worker = Executors.newFixedThreadPool(POOL_SIZE, r -> {
        Thread t = new Thread(r, "jnav-tools");
        t.setDaemon(true); // a call still waiting must not keep the server alive after stdin closed
        return t;
    });

    McpServer(PrintStream out, Path startDir) {
        this(out, startDir, false, new Workspaces(false), FIRST_WAIT, ROOTS_WAIT);
    }

    /** Tests: workspaces without real build tools, a shorter wait for dependency resolution. */
    McpServer(PrintStream out, Path startDir, Workspaces workspaces, Duration firstWait) {
        this(out, startDir, false, workspaces, firstWait, ROOTS_WAIT);
    }

    McpServer(PrintStream out, Path startDir, boolean pinned, Workspaces workspaces, Duration firstWait, Duration rootsWait) {
        this(out, startDir, pinned, workspaces, firstWait, rootsWait, new HeapCleanup());
    }

    McpServer(PrintStream out, Path startDir, boolean pinned, Workspaces workspaces, Duration firstWait, Duration rootsWait,
              HeapCleanup heapCleanup) {
        this.out = out;
        this.heapCleanup = heapCleanup;
        this.startDir = startDir;
        this.pinned = pinned;
        this.workspaces = workspaces;
        this.firstWait = firstWait;
        this.rootsWait = rootsWait;
        this.defaultDir = CompletableFuture.completedFuture(startDir);
    }

    /** @param pinned the directory was given with --project or JNAV_PROJECT_DIR: the client's roots do not replace it */
    public static void runStdio(Path startDir, boolean pinned) throws IOException {
        PrintStream protocol = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
        System.setOut(System.err); // only the protocol may use stdout
        Log.info("mcp server started, dir " + startDir + (pinned ? " (pinned)" : ""));
        McpServer s = new McpServer(protocol, startDir, pinned, new Workspaces(false), FIRST_WAIT, ROOTS_WAIT);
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
                Log.warn("mcp: a line that is not JSON: " + clip(line), null);
                sendError(JsonNull.INSTANCE, -32700, "Parse error");
                continue;
            }
            if (el.isJsonArray()) {
                int ignored = 0;
                JsonElement firstIgnored = null;
                for (JsonElement e : el.getAsJsonArray()) {
                    if (e.isJsonObject()) {
                        safeHandle(e.getAsJsonObject());
                    } else if (ignored++ == 0) {
                        firstIgnored = e;
                    }
                }
                // one line per batch: a long array of numbers must not cost a write per element
                if (ignored > 0) {
                    Log.warn("mcp: a batch with " + ignored + " elements that are not requests, ignored; the first: "
                            + brief(firstIgnored), null);
                }
            } else if (el.isJsonObject()) {
                safeHandle(el.getAsJsonObject());
            } else {
                Log.warn("mcp: a message that is not a request: " + brief(el), null);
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
            Log.error("bad message: " + brief(msg), e);
            JsonElement id = msg.get("id");
            // never answer a response (the client's answer to roots/list)
            if (id != null && !id.isJsonNull() && msg.has("method")) sendError(id, -32600, "Invalid Request: " + e.getMessage());
        }
    }

    void handle(JsonObject msg) {
        JsonElement m = msg.get("method");
        JsonElement id = msg.get("id");
        if (m == null) {
            // such as the arguments of a tool without the request around them
            if (!msg.has("result") && !msg.has("error")) Log.warn("mcp: a message without a method: " + brief(msg), null);
            response(msg);
            return;
        }
        if (!m.isJsonPrimitive() || !m.getAsJsonPrimitive().isString()) {
            Log.warn("mcp: 'method' is not a string: " + brief(msg), null);
            if (id != null && !id.isJsonNull()) sendError(id, -32600, "Invalid Request: 'method' must be a string");
            return;
        }
        String method = m.getAsString();
        JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
        switch (method) {
            case "initialize" -> {
                if (!initialized) clientRoots(params); // a repeated initialize must not drop the roots already known
                reply(id, initializeResult(params));
                warmup();
            }
            case "notifications/initialized" -> {
                // requests to the client are allowed only from here on
                if (!initialized) {
                    initialized = true;
                    if (clientRoots) askRoots();
                }
            }
            case "notifications/roots/list_changed" -> {
                if (initialized && clientRoots) {
                    // calls wait a little for the new roots, as at the start; then they keep the folder they had
                    CompletableFuture<Path> previous = defaultDir;
                    if (previous.isDone()) {
                        CompletableFuture<Path> f = new CompletableFuture<>();
                        f.completeOnTimeout(previous.getNow(startDir), rootsWait.toNanos(), TimeUnit.NANOSECONDS);
                        defaultDir = f;
                    }
                    askRoots();
                }
            }
            case "ping" -> reply(id, new JsonObject());
            case "tools/list" -> reply(id, toolsList());
            case "tools/call" -> {
                long arrived = System.nanoTime();
                heapCleanup.callArrived();
                worker.execute(() -> {
                    try {
                        reply(id, callTool(params, arrived));
                    } finally {
                        heapCleanup.callAnswered();
                    }
                });
            }
            case "resources/list" -> reply(id, single("resources", new JsonArray()));
            case "resources/templates/list" -> reply(id, single("resourceTemplates", new JsonArray()));
            case "prompts/list" -> reply(id, single("prompts", new JsonArray()));
            default -> {
                // notifications a server does not know are normal: clients send ones it may ignore
                if (id != null && !method.startsWith("notifications/")) {
                    Log.warn("mcp: unknown method: " + brief(new JsonPrimitive(method)), null);
                    sendError(id, -32601, "Method not found: " + method);
                }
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
                workspaces.get(defaultDir(rootsWait.plusSeconds(1))).start();
            } catch (Throwable e) {
                Log.error("warmup failed", e);
            }
        }, "jnav-warmup");
        t.setDaemon(true);
        t.start();
    }

    // ---- roots: the client's project folders ----

    /** Notes whether the client can tell its roots; if so (and nothing is pinned) calls wait for them a little. */
    private void clientRoots(JsonObject params) {
        JsonObject caps = params.has("capabilities") && params.get("capabilities").isJsonObject()
                ? params.getAsJsonObject("capabilities") : new JsonObject();
        clientRoots = !pinned && caps.has("roots") && caps.get("roots").isJsonObject();
        JsonElement info = params.get("clientInfo");
        Log.info("mcp client " + (info == null ? "?" : brief(info)) + ", roots: " + caps.has("roots") + (pinned ? " (directory pinned)" : ""));
        if (!clientRoots) return;
        CompletableFuture<Path> f = new CompletableFuture<>();
        f.completeOnTimeout(startDir, rootsWait.toNanos(), TimeUnit.NANOSECONDS);
        defaultDir = f;
    }

    private void askRoots() {
        String id = ROOTS_ID + rootsRequests.incrementAndGet();
        rootsRequest = id;
        JsonObject o = new JsonObject();
        o.addProperty("jsonrpc", "2.0");
        o.addProperty("id", id);
        o.addProperty("method", "roots/list");
        send(o);
    }

    /**
     * A response of the client: only the answer to the last roots/list counts. Read on the reading thread, chosen on
     * another: a root on an unreachable network share must not stop the server from reading the next messages.
     */
    private void response(JsonObject msg) {
        JsonElement id = msg.get("id");
        String expected = rootsRequest;
        if (expected == null || id == null || !id.isJsonPrimitive() || !expected.equals(id.getAsString())) return;
        Thread t = new Thread(() -> rootsAnswer(expected, msg), "jnav-roots");
        t.setDaemon(true);
        t.start();
    }

    private void rootsAnswer(String id, JsonObject msg) {
        Path chosen = null;
        try {
            if (msg.has("result") && msg.get("result").isJsonObject()) {
                JsonObject result = msg.getAsJsonObject("result");
                rootDirs = rootDirs(result);
                chosen = chooseRoot(result, startDir);
            } else Log.info("mcp client gave no roots: " + brief(msg));
        } catch (RuntimeException e) {
            Log.warn("cannot read the client's roots: " + brief(msg), e);
        }
        Path dir = chosen == null ? startDir : chosen;
        if (!id.equals(rootsRequest)) return; // the roots changed again meanwhile: the newer answer decides
        CompletableFuture<Path> f = defaultDir;
        if (!f.complete(dir)) {
            // a later answer (roots changed, or the first answer came after the wait): for the calls from now on
            if (dir.equals(f.getNow(startDir))) return;
            defaultDir = CompletableFuture.completedFuture(dir);
            Thread t = new Thread(() -> {
                try {
                    workspaces.get(dir).start();
                } catch (Throwable e) {
                    Log.error("warmup failed", e);
                }
            }, "jnav-warmup");
            t.setDaemon(true);
            t.start();
        }
        Log.info("default directory: " + dir + (chosen == null ? " (the start directory)" : " (from the client's roots)"));
    }

    /**
     * The directory to search among the client's roots, or null to keep the start directory: it is kept when it lies in
     * one of the roots (the agent runs in a module of it); else the first root with a build at its top, else the first.
     */
    static Path chooseRoot(JsonObject result, Path startDir) {
        List<Path> dirs = rootDirs(result).stream().filter(Files::isDirectory).toList();
        if (dirs.isEmpty()) return null;
        if (dirs.size() > 1) Log.info("client roots: " + dirs + "; one is searched by default, the others with project_dir");
        Path start = real(startDir);
        for (Path d : dirs) {
            if (start.startsWith(real(d))) return null;
        }
        // the real path: c:\x from a client and C:\x from the CLI must name one build (cache entries are keyed by text)
        for (Path d : dirs) {
            for (String f : List.of("settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts", "pom.xml")) {
                if (Files.isRegularFile(d.resolve(f))) return real(d);
            }
        }
        return real(dirs.get(0));
    }

    /** The folders in the client's answer to {@code roots/list}. */
    private static List<Path> rootDirs(JsonObject result) {
        JsonElement roots = result.get("roots");
        if (roots == null || !roots.isJsonArray()) return List.of();
        List<Path> dirs = new ArrayList<>();
        for (JsonElement r : roots.getAsJsonArray()) {
            if (!r.isJsonObject()) continue;
            JsonElement uri = r.getAsJsonObject().get("uri");
            if (uri == null || !uri.isJsonPrimitive() || !uri.getAsJsonPrimitive().isString()) continue;
            Path d = rootDir(uri.getAsString());
            if (d != null) dirs.add(d);
        }
        return dirs;
    }

    /** A {@code file:} URI as a path, or null: other schemes, malformed URIs. {@code file:///c%3A/x} and localhost work. */
    static Path rootDir(String uri) {
        String s = uri.strip();
        try {
            URI u = new URI(s);
            if (!"file".equalsIgnoreCase(u.getScheme())) return null;
            String path = u.getPath();
            if (path == null || path.isEmpty()) return null;
            String host = u.getHost() == null ? u.getAuthority() : u.getHost();
            if (host != null && !host.isEmpty() && !host.equalsIgnoreCase("localhost")) {
                return Path.of(new URI("file", "//" + host + path, null)); // a UNC path on Windows
            }
            return Path.of(new URI("file", null, path, null)).toAbsolutePath().normalize();
        } catch (URISyntaxException e) {
            return unencodedFileUri(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Some clients write {@code file://} + the path as it is: {@code file://C:\x}, {@code file:///home/a b}. */
    private static Path unencodedFileUri(String s) {
        if (!s.regionMatches(true, 0, "file://", 0, 7)) return null;
        String rest = s.substring(7);
        if (rest.regionMatches(true, 0, "localhost/", 0, 10)) rest = rest.substring(9);
        if (rest.matches("^/[A-Za-z]:.*")) rest = rest.substring(1); // file:///C:\x
        try {
            Path p = Path.of(rest);
            return p.isAbsolute() ? p.normalize() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    /** The directory of calls without project_dir; waits for the client's roots at most {@code max}. */
    private Path defaultDir(Duration max) {
        CompletableFuture<Path> f = defaultDir;
        if (f.isDone()) return f.getNow(startDir);
        try {
            return f.get(Math.max(0, max.toNanos()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException e) {
            return startDir;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return startDir;
        }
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
                        + "\"org.springframework.web.client.RestClient\", \"ObjectMapper.readValue(String, Class)\", \"new ObjectMapper\"; "
                        + "\"com.acme:billing-client\" or \"com.acme.billing\" lists the classes of a library or package.\n"
                        + "Result: for a class, its methods and fields (a short class: its whole code); for a method or field, its source code (decompiled if the library has no sources).",
                prop("query", "string", "Class or member name; simple or full names, with or without parameter types. Or a library or package."),
                prop("all_members", "boolean", "Also list private and package-private members. Default false."),
                prop("project_dir", "string", "Project or workspace directory. Default: the project folder.")));
        tools.add(tool("java_source",
                "Read the source code of a dependency or JDK class by line numbers, or search it for a text (who calls a method, "
                        + "where a property is read). Also reads and searches resource files inside dependency jars "
                        + "(for example META-INF/spring/*.imports, META-INF/services/*, *.properties, *.xml). Use it when java_lookup "
                        + "did not show enough context, and instead of unzip and grep.",
                prop("name", "string", "Class name (same forms as java_lookup) or resource path; '*' wildcards are allowed in paths."),
                prop("find", "string", "Show only the lines with this text, in any case; \"a|b\" finds either."),
                prop("from_line", "integer", "First line to show. Default: the beginning."),
                prop("to_line", "integer", "Last line to show. At most 400 lines per call."),
                prop("artifact", "string", "For resources: only jars whose name contains this text, e.g. \"spring-boot-autoconfigure\"."),
                prop("project_dir", "string", "Project or workspace directory. Default: the project folder.")));
        tools.add(tool("java_explain_error",
                "Explain Java compile errors about library classes, all of them in one call: pass the output of the failed build "
                        + "(javac, Gradle or Maven). It shows what really exists in the library: similar methods with correct signatures, "
                        + "overloads, the right import, and what may replace a removed method.",
                prop("compiler_output", "string", "The error output of the build, including the 'symbol:' and 'location:' lines."),
                prop("project_dir", "string", "Project or workspace directory. Default: the project folder.")));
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
        JsonElement sent = params.get("arguments");
        JsonObject args = sent != null && sent.isJsonObject() ? snakeCaseNames(sent.getAsJsonObject()) : new JsonObject();
        String text;
        String outcome = "ok";
        long t0 = System.currentTimeMillis();
        try {
            text = Deadline.call(arrived + REQUEST_BUDGET.toNanos(), () -> runTool(name, args, arrived));
        } catch (BadRequest e) {
            text = e.getMessage();
            outcome = "bad request";
        } catch (Throwable e) {
            Log.error("tool " + Text.oneLine(name, LOGGED_TEXT) + " failed", e);
            text = "jnav internal error: " + e + ". Details: " + Log.file();
            outcome = "internal error";
        }
        text = Lookup.cap(text);
        // the arguments as the model sent them: the names it guessed wrong are what the log is read for
        Log.info("tool " + Text.oneLine(name, LOGGED_TEXT) + " " + (sent == null ? "(no arguments)" : brief(sent)) + " -> " + outcome + ", "
                + text.length() + " chars in " + (System.currentTimeMillis() - t0) + " ms after "
                + (System.nanoTime() - arrived) / 1_000_000 + " ms since arrival: " + Text.oneLine(text.lines().findFirst().orElse(""), 120));
        JsonObject r = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject c = new JsonObject();
        c.addProperty("type", "text");
        c.addProperty("text", text);
        content.add(c);
        r.add("content", content);
        r.addProperty("isError", !outcome.equals("ok"));
        return r;
    }

    /** How much of one text the log keeps. */
    private static final int LOGGED_TEXT = 300;
    /** How much of one JSON value the log keeps: an array of many short lines is long too. */
    private static final int LOGGED_JSON = 2000;

    /** For the log: {@code s} cut to {@value #LOGGED_TEXT} chars, saying how long it was. */
    private static String clip(String s) {
        return clip(s, LOGGED_TEXT);
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "... (" + s.length() + " chars)";
    }

    /** For the log: JSON with every long string cut, and cut as a whole, so a pasted build output does not fill the log. */
    static String brief(JsonElement e) {
        return clip(briefCopy(e).toString(), LOGGED_JSON);
    }

    private static JsonElement briefCopy(JsonElement e) {
        if (e.isJsonObject()) {
            JsonObject o = new JsonObject();
            for (Map.Entry<String, JsonElement> m : e.getAsJsonObject().entrySet()) o.add(clip(m.getKey()), briefCopy(m.getValue()));
            return o;
        }
        if (e.isJsonArray()) {
            JsonArray a = new JsonArray();
            for (JsonElement x : e.getAsJsonArray()) a.add(briefCopy(x));
            return a;
        }
        if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) return new JsonPrimitive(clip(e.getAsString()));
        return e;
    }

    private String runTool(String name, JsonObject args, long arrived) {
        Path dir = projectDir(str(args, "project_dir"));
        if (onUnknownShare(dir)) {
            throw new BadRequest("project_dir is a network path that the user has not allowed: " + dir + ". Use the project folder "
                    + "(no project_dir), or ask the user to run in a terminal: jnav init " + Trust.quoted(dir));
        }
        if (isLinkAway(dir)) {
            throw new BadRequest("project_dir is a link to another computer: " + dir + ". Pass the path it leads to.");
        }
        if (!Files.isDirectory(dir)) throw new BadRequest("project_dir does not exist: " + dir);
        Workspace ws = workspaces.get(dir);
        // what is left of the wait after the queue and the discovery of the builds
        Duration firstWait = this.firstWait.minusNanos(System.nanoTime() - arrived);
        if (firstWait.isNegative()) firstWait = Duration.ZERO;
        return switch (name == null ? "" : name) {
            case "java_lookup" -> {
                String q = mainArgument(args, "query", "name", "class", "symbol");
                if (q == null) throw new BadRequest("Missing 'query'. Example: {\"query\": \"RestClient.Builder.baseUrl\"}");
                yield Lookup.run(ws.index(firstWait), ws, q, bool(args, "all_members"), style(args, ws));
            }
            case "java_source" -> {
                String n = mainArgument(args, "name", "class", "query", "path");
                yield SourceOp.run(ws.index(firstWait), ws, n, integer(args, "from_line"), integer(args, "to_line"),
                        textToFind(args), str(args, "artifact"), style(args, ws));
            }
            case "java_explain_error" -> {
                String o = mainArgument(args, "compiler_output", "output", "error", "text");
                if (o == null) {
                    throw new BadRequest("Missing 'compiler_output'. Pass the error output of the build, including the "
                            + "'symbol:' and 'location:' lines: {\"compiler_output\": \"App.java:3: error: cannot find symbol ...\"}");
                }
                yield ExplainError.run(ws.index(firstWait), ws, o, style(args, ws));
            }
            default -> throw new BadRequest("Unknown tool: " + name + ". Tools: java_lookup, java_source, java_explain_error.");
        };
    }

    /** The hints of an answer for one module repeat its directory. Asked after the index is there: it knows the modules. */
    private static Style style(JsonObject args, Workspace ws) {
        return str(args, "project_dir") != null && ws.modules().narrowed() ? Style.MCP.in(ws.dir()) : Style.MCP;
    }

    /**
     * The call's project_dir: absolute as given, a {@code file:} URI (agents see roots as URIs), or relative to the
     * project folder ("." is the project, not the server's start directory); without one, the project folder.
     */
    private Path projectDir(String pd) {
        if (pd == null) return defaultDir(Deadline.atMost(rootsWait));
        Path p;
        if (pd.regionMatches(true, 0, "file:", 0, 5)) {
            p = rootDir(pd);
            if (p == null) throw new BadRequest("project_dir is not a directory path or file: URI: " + pd);
            return p;
        }
        try {
            p = Dirs.userPath(pd);
        } catch (InvalidPathException e) {
            throw new BadRequest("project_dir is not a valid path: " + pd);
        }
        return p.isAbsolute() ? p : defaultDir(Deadline.atMost(rootsWait)).resolve(p).normalize();
    }

    /**
     * On a share of another computer where neither the project folders nor a trusted directory lie. Opening it would make
     * Windows log in there, and agents run read-only tools without asking. Compares the text of the paths only.
     */
    private boolean onUnknownShare(Path dir) {
        if (!NetworkPaths.isForeign(dir, startDir)) return false;
        List<Path> known = new ArrayList<>(Trust.list());
        known.add(defaultDir(Deadline.atMost(rootsWait))); // waits for the client's roots
        known.addAll(rootDirs);
        return known.stream().allMatch(k -> NetworkPaths.isForeign(dir, k));
    }

    /** Through a link inside one of the project folders, see {@link #onUnknownShare}: the project may have brought the link. */
    private boolean isLinkAway(Path dir) {
        List<Path> projects = new ArrayList<>(rootDirs);
        projects.add(startDir);
        return projects.stream().anyMatch(p -> !NetworkPaths.isForeign(dir, p) && NetworkPaths.leadsAway(dir, p));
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

    /** {@code projectDir} and {@code project-dir} as {@code project_dir}; a name already spelled that way wins. */
    private static JsonObject snakeCaseNames(JsonObject args) {
        JsonObject out = new JsonObject();
        for (Map.Entry<String, JsonElement> e : args.entrySet()) {
            String name = e.getKey().replaceAll("([a-z0-9])([A-Z])", "$1_$2").replace('-', '_').toLowerCase(Locale.ROOT);
            if (name.equals(e.getKey()) || !args.has(name)) out.add(name, e.getValue());
        }
        return out;
    }

    /**
     * The argument a tool cannot do without: under one of these names or, if there is none, the only text under a name no
     * tool has. Clients may give the model just the names of the tools and load their parameters on request; a model that
     * skips this guesses, and an ignored argument would get a wrong answer instead of an error.
     */
    private static String mainArgument(JsonObject args, String... names) {
        String known = first(args, names);
        if (known != null) return known;
        List<String> others = args.keySet().stream().filter(k -> !OTHER_PARAMETERS.contains(k) && str(args, k) != null).toList();
        return others.size() == 1 ? str(args, others.get(0)) : null;
    }

    /** Other names only next to one for the class: alone such an argument names the class ({@link #mainArgument}). */
    private static String textToFind(JsonObject args) {
        String find = str(args, "find");
        if (find != null || first(args, "name", "class", "query", "path") == null) return find;
        return first(args, "pattern", "search", "grep", "text");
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
