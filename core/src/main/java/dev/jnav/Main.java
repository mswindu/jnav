package dev.jnav;

import dev.jnav.build.BuildDiscovery;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.MavenSetup;
import dev.jnav.config.MavenConfig;
import dev.jnav.config.Trust;
import dev.jnav.index.ClassIndex;
import dev.jnav.mcp.McpServer;
import dev.jnav.ops.ExplainError;
import dev.jnav.ops.InitOps;
import dev.jnav.ops.Lookup;
import dev.jnav.ops.SourceOp;
import dev.jnav.ops.StatusOp;
import dev.jnav.ops.Style;
import dev.jnav.ops.TrustOp;
import dev.jnav.util.Dirs;
import dev.jnav.util.Log;
import dev.jnav.util.Proc;
import dev.jnav.util.Text;
import dev.jnav.workspace.Workspace;
import dev.jnav.workspace.Workspaces;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;

public final class Main {
    /** From the Maven project version (filtered {@code jnav/version.properties}). */
    public static final String VERSION = readVersion();
    private static final Duration CLI_WAIT = Duration.ofMinutes(25);

    private final InputStream in;
    private final PrintStream out;
    private final PrintStream err;

    /** One command with the streams of this process (or, in tests, others). */
    Main(InputStream in, PrintStream out, PrintStream err) {
        this.in = in;
        this.out = out;
        this.err = err;
    }

    public static void main(String[] argv) {
        // in mcp mode stdout belongs to the protocol, which McpServer opens itself
        boolean mcp = argv.length > 0 && argv[0].equals("mcp");
        PrintStream out = mcp ? System.err : new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        int code = new Main(System.in, out, System.err).run(argv);
        out.flush();
        System.exit(code);
    }

    /** Runs the command and returns the exit code of the process. */
    int run(String... argv) {
        if (argv.length == 0) {
            usage(err);
            return 2;
        }
        String cmd = argv[0];
        List<String> args = new ArrayList<>(Arrays.asList(argv).subList(1, argv.length));
        if (!args.isEmpty() && (args.get(0).equals("--help") || args.get(0).equals("-h"))) {
            usage(out); // "jnav explain-error --help" must not read a file named --help
            return 0;
        }
        int code = 0;
        Dirs.protect();
        try {
            switch (cmd) {
                case "mcp" -> {
                    boolean pinned = args.contains("--project") || args.contains("-p")
                            || System.getenv("JNAV_PROJECT_DIR") != null && !System.getenv("JNAV_PROJECT_DIR").isBlank();
                    McpServer.runStdio(projectDir(args), pinned);
                }
                case "lookup" -> {
                    Path dir = projectDir(args);
                    boolean all = flag(args, "--all");
                    if (args.isEmpty()) code = usageError("jnav lookup <class or member>");
                    else {
                        Workspace ws = new Workspace(dir, true);
                        ClassIndex ix = ws.index(CLI_WAIT);
                        out.println(Lookup.run(ix, ws, String.join(" ", args), all, style(ws)));
                    }
                }
                case "source" -> {
                    Path dir = projectDir(args);
                    String artifact = option(args, "--artifact");
                    String find = option(args, "--find");
                    if (args.isEmpty()) code = usageError("jnav source <class or resource> [from_line] [to_line] [--find <text>]");
                    else {
                        Integer from = args.size() > 1 ? parseInt(args.get(1)) : null;
                        Integer to = args.size() > 2 ? parseInt(args.get(2)) : null;
                        Workspace ws = new Workspace(dir, true);
                        ClassIndex ix = ws.index(CLI_WAIT);
                        out.println(SourceOp.run(ix, ws, args.get(0), from, to, find, artifact, style(ws)));
                    }
                }
                case "explain-error" -> {
                    Path dir = projectDir(args);
                    String text = Text.decode(args.isEmpty() || args.get(0).equals("-")
                            ? in.readAllBytes()
                            : Files.readAllBytes(Dirs.userPath(args.get(0))));
                    Workspace ws = new Workspace(dir, true);
                    ClassIndex ix = ws.index(CLI_WAIT);
                    out.println(ExplainError.run(ix, ws, text, style(ws)));
                }
                case "status" -> {
                    Workspace ws = new Workspace(projectDir(args), true);
                    ClassIndex ix = ws.index(CLI_WAIT);
                    out.println(StatusOp.run(ws, ix));
                }
                case "trust" -> code = trust(args);
                case "init-probe" -> out.print(InitOps.probe(args.stream().map(Dirs::userPath).toList()));
                case "warm" -> {
                    List<Path> trust = new ArrayList<>();
                    for (String p; (p = option(args, "--trust")) != null; ) trust.add(Dirs.userPath(p));
                    InitOps.warm(new Workspaces(false), args.stream().map(Dirs::userPath).toList(), trust, out::println);
                }
                case "maven" -> {
                    try {
                        code = maven(args);
                    } catch (InvalidPathException e) {
                        code = usageError("invalid path: " + e.getInput());
                    }
                }
                case "untrust" -> {
                    if (args.isEmpty()) code = usageError("jnav untrust <dir>");
                    else out.print(TrustOp.untrust(Dirs.userPath(args.get(0))));
                }
                case "trusted" -> {
                    List<Path> list = Trust.list();
                    if (list.isEmpty()) out.println("No trusted directories. Add one with: jnav trust <dir>");
                    for (Path p : list) out.println(p);
                }
                case "cache" -> {
                    if (args.isEmpty() || !args.get(0).equals("clean")) code = usageError("jnav cache clean");
                    else {
                        cleanCache(Dirs.cacheDir());
                        out.println("Cache cleaned: " + Dirs.cacheDir());
                    }
                }
                case "version", "--version", "-v" -> out.println("jnav " + VERSION + " (Java " + Runtime.version() + ")");
                case "help", "--help", "-h" -> usage(out);
                default -> code = usageError("unknown command: " + cmd);
            }
        } catch (Throwable e) {
            Log.error("command " + cmd + " failed", e);
            err.println("jnav: " + e + " (details: " + Log.file() + ")");
            code = 1;
        }
        return code;
    }

    /** {@code jnav trust [dir]}: allows running the builds in dir and shows what was found there. */
    private int trust(List<String> args) throws IOException {
        boolean folder = flag(args, "--folder");
        boolean force = flag(args, "--force");
        if (args.size() > 1 || args.stream().anyMatch(s -> s.startsWith("--"))) return usageError("jnav trust [dir] [--folder] [--force]");
        Path dir = args.isEmpty() ? Path.of("") : Dirs.userPath(args.get(0));
        if (!Files.isDirectory(dir)) return usageError("not a directory: " + dir.toAbsolutePath());
        TrustOp.Answer a = TrustOp.trust(dir, folder ? TrustOp.Scope.FOLDER : TrustOp.Scope.BUILDS, force);
        (a.exitCode() == 0 ? out : err).print(a.text());
        return a.exitCode();
    }

    /** {@code jnav maven [dir] [options]}: shows or changes how jnav runs Maven for the builds in dir. */
    private int maven(List<String> args) throws IOException {
        boolean reset = flag(args, "--reset");
        String settings = option(args, "--settings");
        String global = option(args, "--global-settings");
        String repo = option(args, "--repo");
        String home = option(args, "--home");
        String plugin = option(args, "--plugin-version");
        List<String> extra = new ArrayList<>();
        for (String a; (a = option(args, "--arg")) != null; ) extra.add(a);
        boolean clearArgs = flag(args, "--no-args");
        Map<String, String> env = new TreeMap<>();
        for (String a; (a = option(args, "--env")) != null; ) {
            int eq = a.indexOf('=');
            if (eq <= 0 || !a.substring(0, eq).matches("[A-Za-z_][A-Za-z0-9_.\\-]*")) {
                // not shown: the value may be a password, or the whole text if NAME= was forgotten; stderr ends up in logs and in the agent's context
                return usageError("--env takes NAME=value (an empty value removes NAME): " + (eq < 0 ? "there is no = in it" : "the part before = is not a name of letters, digits, _ . -"));
            }
            env.put(a.substring(0, eq), a.substring(eq + 1));
        }
        boolean clearEnv = flag(args, "--no-env");
        if (clearEnv && !env.isEmpty()) return usageError("--env and --no-env together: clear first, then set");
        Boolean compile = flag(args, "--compile") ? Boolean.TRUE : flag(args, "--no-compile") ? Boolean.FALSE : null;
        if (args.size() > 1 || args.stream().anyMatch(s -> s.startsWith("--"))) {
            return usageError("jnav maven [dir] [--settings <file>] [--global-settings <file>] [--repo <dir>] [--home <maven dir>]"
                    + " [--plugin-version <v>] [--arg <maven argument>]... [--no-args] [--env NAME=value]... [--no-env]"
                    + " [--compile|--no-compile] [--reset]");
        }
        Path dir = (args.isEmpty() ? Path.of("") : Dirs.userPath(args.get(0))).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) return usageError("not a directory: " + dir);
        settings = absolute(settings);
        global = absolute(global);
        repo = absolute(repo);
        home = absolute(home);
        if (settings != null && !Files.isRegularFile(Path.of(settings))) return usageError("no such file: " + settings);
        if (global != null && !Files.isRegularFile(Path.of(global))) return usageError("no such file: " + global);
        if (home != null && !Files.isRegularFile(Path.of(home, "bin", Dirs.isWindows() ? "mvn.cmd" : "mvn"))) {
            return usageError("not a Maven installation (no bin/" + (Dirs.isWindows() ? "mvn.cmd" : "mvn") + "): " + home);
        }
        if (Dirs.isWindows()) {
            // Maven runs through cmd.exe, which would expand %NAME% inside arguments.
            for (String s : concat(extra, settings, global, repo, home)) {
                if (s.contains("%") || s.contains("\"")) {
                    return usageError("'%' and '\"' are not supported in Maven arguments and paths on Windows: " + Proc.masked(s));
                }
            }
        }
        if (reset) out.println(MavenConfig.reset(dir) ? "Removed the jnav Maven options for " + Trust.canonical(dir) : "No jnav Maven options for " + dir);
        boolean change = settings != null || global != null || repo != null || home != null || plugin != null || !extra.isEmpty()
                || clearArgs || compile != null || !env.isEmpty() || clearEnv;
        if (change) {
            MavenConfig.update(dir, new MavenConfig.Entry(settings, global, repo, home,
                    plugin, clearArgs ? List.of() : extra.isEmpty() ? null : extra, compile,
                    clearEnv ? Map.of() : env.isEmpty() ? null : env));
            if (!env.isEmpty()) out.println("Note: --env values are stored in plain text in " + MavenConfig.file() + ".");
            out.println("Saved in " + MavenConfig.file() + " for " + Trust.canonical(dir) + " and the builds below it.");
            out.println("The dependency lists are resolved again on the next call.");
        }
        List<BuildRoot> builds = BuildDiscovery.discover(dir).stream().filter(b -> b.kind() == BuildRoot.Kind.MAVEN).toList();
        if (builds.isEmpty()) {
            out.println("No Maven build found in " + dir + ".");
            return 0;
        }
        for (BuildRoot b : builds) {
            out.println("Maven build " + b.dir() + ":");
            for (String line : MavenSetup.detect(b.dir()).describe()) out.println("  " + line);
        }
        if (!change && !reset) {
            out.println("""
                    Detected automatically. To change for a directory and the builds below it:
                      jnav maven <dir> --settings <settings.xml>   --repo <local repository>   --home <Maven directory>
                      jnav maven <dir> --arg -Pprofile --arg -Dprop=value   (--no-args clears)
                      jnav maven <dir> --env NAME=value   variables for ${env.NAME} in settings.xml (NAME= removes, --no-env clears)
                      jnav maven <dir> --plugin-version <maven-dependency-plugin version>
                      jnav maven <dir> --compile      allow 'mvn compile' when Maven < 3.9 cannot resolve modules otherwise
                      jnav maven <dir> --reset""");
        }
        return 0;
    }

    private static List<String> concat(List<String> list, String... more) {
        List<String> out = new ArrayList<>(list);
        for (String s : more) if (s != null) out.add(s);
        return out;
    }

    /** A path option as stored in maven.json: absolute, with ~ expanded. */
    private static String absolute(String p) {
        return p == null ? null : Dirs.userPath(p).toAbsolutePath().normalize().toString();
    }

    private static String readVersion() {
        try (InputStream in = Main.class.getResourceAsStream("/jnav/version.properties")) {
            if (in != null) {
                Properties p = new Properties();
                p.load(in);
                String v = p.getProperty("version");
                if (v != null && !v.isBlank() && !v.startsWith("${")) return v.trim();
            }
        } catch (IOException ignored) {
            // fall through
        }
        return "dev";
    }

    /** The commands an answer for one module names repeat its directory, unless they are run there anyway. */
    private static Style style(Workspace ws) {
        return ws.modules().narrowed() && !ws.dir().equals(Path.of("").toAbsolutePath()) ? Style.CLI.in(ws.dir()) : Style.CLI;
    }

    private static Path projectDir(List<String> args) {
        String p = option(args, "--project");
        if (p == null) p = option(args, "-p");
        if (p == null) p = System.getenv("JNAV_PROJECT_DIR");
        return Dirs.userPath(p == null || p.isBlank() ? "" : p).toAbsolutePath().normalize();
    }

    private static String option(List<String> args, String name) {
        int i = args.indexOf(name);
        if (i < 0 || i + 1 >= args.size()) return null;
        String v = args.get(i + 1);
        args.remove(i + 1);
        args.remove(i);
        return v;
    }

    private static boolean flag(List<String> args, String name) {
        return args.remove(name);
    }

    private static Integer parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private int usageError(String msg) {
        err.println("jnav: " + msg);
        err.println("Run 'jnav help' for usage.");
        return 2;
    }

    /** Deletes what jnav can make again; the CDS archives are the launcher's, and a running Maven may use the extension. */
    static void cleanCache(Path cache) throws IOException {
        for (String sub : List.of("classpath", "decompiled", "logs")) deleteTree(cache.resolve(sub));
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    private static void usage(PrintStream to) {
        to.println("""
                jnav %s - navigate the code of Java dependencies (jars) and the JDK for AI agents

                Usage:
                  jnav mcp                                  MCP server on stdio (started by the agent)
                  jnav lookup <class or member> [--all]     class outline or member code; library (group:artifact) or
                                                            package: its classes
                  jnav source <class|resource> [from] [to] [--find <text>] [--artifact <text>]
                  jnav explain-error [file|-]               explain compile errors (reads stdin by default)
                  jnav status                               builds, coverage, cache, JDK
                  jnav trust [dir] [--folder] [--force]     allow running Gradle/Maven for the builds in dir (default:
                                                            current); --folder: also for builds that appear there later
                  jnav untrust <dir> | jnav trusted         manage trusted directories
                  jnav maven [dir] [options]                show how Maven is run for the builds in dir (detected:
                                                            IntelliJ IDEA settings, .mvn/maven.config, mvnw, PATH);
                                                            change with --settings <file>, --repo <dir>, --home <dir>,
                                                            --arg <arg>, --env NAME=value, --plugin-version <v>,
                                                            --compile, --reset
                  jnav cache clean                          delete cached dependency lists, decompiled code and logs
                  jnav init [dir...]                        set up the coding agents found on this machine, allow the
                                                            builds in dir (default: current) and resolve them;
                                                            [--yes] [--trust <dir>] [--trust-folder] [--dry-run]
                                                            [--remove] [--agent <name>] [--pin <dir>]
                  jnav doctor [dir]                         check Java, the agents, the builds in dir and the MCP server;
                                                            changes nothing
                  jnav mcp-config [--project <dir>]         print the MCP server entry for agent settings
                  jnav java                                 show which JDK runs jnav
                  jnav version

                Options: --project <dir> (default: current directory or JNAV_PROJECT_DIR)

                Maven examples (run in the project root):
                  jnav maven .                              settings.xml, repository and Maven in use, and why
                  jnav maven . --settings settings.xml      use this file for every build below; the path is stored as
                                                            absolute. Without it jnav tries a settings.xml next to a
                                                            build's pom.xml first (mvn itself ignores that file)
                  jnav maven . --reset                      back to automatic detection

                Update: npm install -g @mswindu/jnav@latest, then jnav init (if you set up the agents with it)
                        and restart the agent
                """.formatted(VERSION));
    }
}
