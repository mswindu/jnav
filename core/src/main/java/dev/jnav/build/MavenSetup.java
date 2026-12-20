package dev.jnav.build;

import dev.jnav.config.MavenConfig;
import dev.jnav.config.Trust;
import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;
import dev.jnav.util.PathText;
import dev.jnav.util.Proc;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How jnav runs Maven for one build: which Maven, settings file, local repository and extra
 * arguments, each with where it came from. Detected without any setup, in this order:
 * {@code jnav maven} options, the project's {@code .mvn/maven.config}, {@code MAVEN_ARGS}, a settings file that
 * lies in the project ({@link OwnSettings}; Maven itself ignores it), the IntelliJ IDEA project's Maven settings, Maven's defaults ({@code ~/.m2/settings.xml}, the
 * installation's {@code conf/settings.xml}).
 *
 * <p>The settings file in the project may be meant for CI and not work here: {@link MavenResolver} then tries the ones
 * that would be used without it.
 *
 * <p>Detection runs every few seconds as part of the cache key, so it only reads small files and
 * never throws on odd values (a quoted or invalid path is kept as text).
 */
public final class MavenSetup {
    /** A value and where it came from, for {@code jnav status}. */
    public record Value(String value, String source) {
        /** The value as a path, or null if it is not a valid path. */
        public Path path() {
            return toPath(value);
        }
    }

    /**
     * One way to start Maven. {@code home} is the Maven installation (null for mvnw). On Windows its
     * {@code bin} is put first on the child's PATH and the command is a bare {@code mvn}: a quoted program
     * path breaks {@code cmd /c} quoting.
     */
    public record Launcher(String label, Path home, Kind kind) {
        public enum Kind { EXPLICIT, IDEA_CUSTOM, WRAPPER, PATH, IDEA_BUNDLED }

        Path binDir() {
            return home == null ? null : home.resolve("bin");
        }

        boolean wrapper() {
            return kind == Kind.WRAPPER;
        }

        /** Set by the user with jnav maven --home: no fallback to other installations. */
        boolean explicit() {
            return kind == Kind.EXPLICIT;
        }

        /** Started by its full path (not by name through PATH). */
        boolean byPath() {
            return kind == Kind.EXPLICIT || kind == Kind.IDEA_CUSTOM || kind == Kind.IDEA_BUNDLED;
        }
    }

    /** {@link Value#source} of a settings file that merely lies in the project. */
    static final String OWN = "found in the project";
    private static final String WIN_TOOL = "mvn.cmd";
    private static final Pattern XML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern ENV_REF = Pattern.compile("\\$\\{env\\.([A-Za-z0-9_.\\-]+)}");
    private static final Pattern OPTION_WITH_VALUE = Pattern.compile("^(-s|--settings|-gs|--global-settings|-D)\\s+(.+)$");

    final Path root;
    final MavenConfig.Effective config;
    final IdeaMaven.Settings idea;
    /** {@code .mvn/} directory Maven uses for this build (searched upwards like Maven does), or null. */
    final Path mvnDir;
    /** {@code .mvn/maven.config} of that directory, or null. */
    final Path mavenConfigFile;
    private final Map<String, String> projectArgs;
    private final List<String> envTokens;
    private final Map<String, String> envArgs;
    private List<Launcher> launchers;
    /** Variables the mvn script gets from ~/.mavenrc and friends. */
    private final Map<String, String> rcVars;
    /** The settings file that lies in the project, if it is used: null if there is none or the user chose another. */
    private final Path ownSettings;
    /** Files on other computers that the project names may be opened, see {@link NetworkPaths}. */
    private final boolean opensNetwork;

    private MavenSetup(Path root, boolean lookForOwnSettings, boolean opensNetwork) {
        this.opensNetwork = opensNetwork;
        this.root = root.toAbsolutePath().normalize();
        this.config = MavenConfig.forDir(this.root);
        this.idea = IdeaMaven.of(this.root);
        this.mvnDir = findMvnDir(this.root);
        Path mc = mvnDir == null ? null : mvnDir.resolve("maven.config");
        this.mavenConfigFile = mc != null && NetworkPaths.isFile(mc) ? mc : null;
        this.projectArgs = parseArgs(readTokens(mavenConfigFile), this.root);
        this.envTokens = splitCommandLine(System.getenv("MAVEN_ARGS"));
        this.envArgs = parseArgs(envTokens, this.root);
        this.rcVars = MavenRc.variables(rcSkipped());
        Path own = lookForOwnSettings && chosenSettings() == null ? OwnSettings.find(this.root) : null;
        this.ownSettings = own == null || own.equals(otherSettings().path()) ? null : own;
    }

    public static MavenSetup detect(Path root) {
        return new MavenSetup(root, true, Trust.isTrusted(root));
    }

    /**
     * For the cache key, which a trusted build and its untrusted copies must share: files the project names on other
     * computers are never opened, so the key has their path, not their content.
     */
    static MavenSetup forKey(Path root) {
        return new MavenSetup(root, true, false);
    }

    /** The same build without the settings file that lies in the project, or null if that one is not used. */
    MavenSetup withoutOwnSettings() {
        return ownSettings == null ? null : new MavenSetup(root, false, opensNetwork);
    }

    // ---- settings, local repository -------------------------------------------------------------------

    /** A path on another computer that the project chose, not the user: not opened before the build is trusted. */
    private boolean notOpened(Value v) {
        boolean fromProject = v.source().startsWith("project ") || v.source().startsWith("IntelliJ");
        return !opensNetwork && fromProject && v.path() != null && NetworkPaths.isForeign(v.path(), root);
    }

    /** The file to read, or null: not a valid path, or {@link #notOpened}. */
    private Path openable(Value v) {
        return notOpened(v) ? null : v.path();
    }

    /** The user settings file Maven uses (may not exist). */
    public Value settings() {
        Value chosen = chosenSettings();
        if (chosen != null) return chosen;
        return ownSettings != null ? new Value(ownSettings.toString(), OWN) : otherSettings();
    }

    /** The file set for jnav or for every Maven run of the build, or null. */
    private Value chosenSettings() {
        MavenConfig.Entry c = config.entry();
        if (c.settings() != null) return new Value(abs(c.settings()), "jnav maven (" + config.origin().get("settings") + ")");
        if (projectArgs.containsKey("settings")) return new Value(projectArgs.get("settings"), "project " + rel(mavenConfigFile));
        if (envArgs.containsKey("settings")) return new Value(envArgs.get("settings"), "MAVEN_ARGS");
        return null;
    }

    /** The file used when nobody chose one and none lies in the project. */
    private Value otherSettings() {
        if (idea != null && idea.userSettingsFile() != null) {
            Value v = new Value(abs(idea.userSettingsFile()), ideaSource());
            if (notOpened(v) || isFile(v.path())) return v;
        }
        return new Value(Dirs.home().resolve(".m2").resolve("settings.xml").toString(), "Maven default");
    }

    private boolean passSettings() {
        String src = settings().source();
        return ownSettings != null || src.startsWith("jnav maven") || src.startsWith("IntelliJ");
    }

    /**
     * The global settings file: set explicitly (jnav maven, maven.config, MAVEN_ARGS), else the
     * {@code conf/settings.xml} of the Maven installation jnav starts first (companies often put the
     * mirror there), or null if unknown (mvnw).
     */
    public Value globalSettings() {
        MavenConfig.Entry c = config.entry();
        if (c.globalSettings() != null) return new Value(abs(c.globalSettings()), "jnav maven (" + config.origin().get("globalSettings") + ")");
        if (projectArgs.containsKey("globalSettings")) return new Value(projectArgs.get("globalSettings"), "project " + rel(mavenConfigFile));
        if (envArgs.containsKey("globalSettings")) return new Value(envArgs.get("globalSettings"), "MAVEN_ARGS");
        List<Launcher> ls = launchers();
        if (!ls.isEmpty() && ls.get(0).home() != null) {
            Path g = ls.get(0).home().resolve("conf").resolve("settings.xml");
            if (Files.isRegularFile(g)) return new Value(g.toString(), "Maven installation");
        }
        return null;
    }

    /** The local repository Maven uses, and where that comes from. */
    public Value localRepo() {
        MavenConfig.Entry c = config.entry();
        if (c.localRepo() != null) return new Value(abs(c.localRepo()), "jnav maven (" + config.origin().get("localRepo") + ")");
        if (projectArgs.containsKey("repo")) return new Value(projectArgs.get("repo"), "project " + rel(mavenConfigFile));
        if (envArgs.containsKey("repo")) return new Value(envArgs.get("repo"), "MAVEN_ARGS");
        if (idea != null && idea.localRepository() != null) return new Value(abs(idea.localRepository()), ideaSource());
        // The project's file does not choose the repository: one meant for CI often puts it inside the project.
        Value s = ownSettings != null ? otherSettings() : settings();
        String fromSettings = localRepositoryOf(openable(s), this::env);
        if (fromSettings != null) return new Value(fromSettings, "<localRepository> in " + s.value());
        Value g = globalSettings();
        String fromGlobal = g == null ? null : localRepositoryOf(openable(g), this::env);
        if (fromGlobal != null) return new Value(fromGlobal, "<localRepository> in " + g.value());
        return new Value(Dirs.home().resolve(".m2").resolve("repository").toString(), "Maven default");
    }

    private boolean passLocalRepo() {
        String src = localRepo().source();
        return ownSettings != null || src.startsWith("jnav maven") || src.startsWith("IntelliJ");
    }

    /** Arguments jnav adds to every Maven run of this build. */
    public List<String> args() {
        List<String> out = new ArrayList<>();
        if (passSettings()) {
            out.add("-s");
            out.add(settings().value());
        }
        MavenConfig.Entry c = config.entry();
        if (c.globalSettings() != null) {
            out.add("-gs");
            out.add(abs(c.globalSettings()));
        }
        if (passLocalRepo()) out.add("-Dmaven.repo.local=" + localRepo().value());
        out.addAll(ideaProperties());
        if (c.args() != null) out.addAll(c.args());
        return out;
    }

    // ---- environment -----------------------------------------------------------------------------------

    /**
     * Environment variables jnav adds to Maven's process, with their source: the IntelliJ IDEA Maven Runner
     * settings, then {@code jnav maven --env} (wins). Values may be secrets: show only the names.
     */
    public Map<String, Value> extraEnv() {
        Map<String, Value> out = new LinkedHashMap<>();
        if (idea != null) idea.runnerEnv().forEach((k, v) -> out.put(k, new Value(v, "IntelliJ IDEA Maven Runner settings in " + idea.ideaDir())));
        Map<String, String> c = config.entry().env();
        if (c != null) c.forEach((k, v) -> out.put(k, new Value(v, "jnav maven (" + config.origin().get("env") + ")")));
        return out;
    }

    /**
     * {@code -D} properties from IntelliJ IDEA. From the importer's VM options all of them: IDEA resolves
     * dependencies with them, as jnav does. From the Runner's VM options and Properties only network and TLS
     * settings (proxy, truststore): the rest is for running goals and could switch profiles, so the classpath
     * would differ from the one IDEA shows. Never the local repository: it is detected separately. Other VM
     * options are not passed: they belong in MAVEN_OPTS, which breaks on paths with spaces in mvn.cmd.
     */
    public List<String> ideaProperties() {
        if (idea == null) return List.of();
        Map<String, String> props = new LinkedHashMap<>();
        dProperties(idea.importerVmOptions(), props, false);
        dProperties(idea.runnerVmOptions(), props, true);
        idea.runnerProperties().forEach((k, v) -> { if (networkProperty(k)) props.put(k, v); });
        List<String> out = new ArrayList<>();
        props.forEach((k, v) -> {
            if (!k.startsWith("maven.repo.local")) out.add("-D" + k + (v == null ? "" : "=" + v));
        });
        return out;
    }

    private static void dProperties(String vmOptions, Map<String, String> into, boolean networkOnly) {
        for (String t : splitCommandLine(vmOptions)) {
            if (!t.startsWith("-D") || t.length() < 3) continue;
            int eq = t.indexOf('=');
            String k = eq < 0 ? t.substring(2) : t.substring(2, eq);
            if (networkOnly && !networkProperty(k)) continue;
            into.put(k, eq < 0 ? null : t.substring(eq + 1));
        }
    }

    private static boolean networkProperty(String k) {
        return k.startsWith("javax.net.ssl.") || k.startsWith("http.") || k.startsWith("https.") || k.startsWith("socksProxy")
                || k.startsWith("java.net.") || k.startsWith("jdk.tls.") || k.startsWith("maven.wagon.") || k.startsWith("aether.connector.");
    }

    /**
     * Value of an environment variable as Maven will see it, or null if nothing sets it. The rc files run
     * inside Maven's process after our environment is applied, so they win; then jnav/IDEA variables, then
     * the environment jnav runs in.
     */
    public String env(String name) {
        for (Map.Entry<String, String> e : rcVars.entrySet()) {
            if (sameName(e.getKey(), name)) return e.getValue();
        }
        for (Map.Entry<String, Value> e : extraEnv().entrySet()) {
            if (sameName(e.getKey(), name)) return e.getValue().value();
        }
        return System.getenv(name);
    }

    private static boolean sameName(String a, String b) {
        return Dirs.isWindows() ? a.equalsIgnoreCase(b) : a.equals(b);
    }

    /** Set by the mvn script itself (or by jnav for it), so a {@code ${env.X}} with these names always resolves. */
    private static final Set<String> SET_BY_MVN = Set.of(
            "MAVEN_PROJECTBASEDIR", "MAVEN_HOME", "MAVEN_CMD_LINE_ARGS", "MAVEN_MAIN_CLASS", "CLASSWORLDS_JAR", "CLASSWORLDS_LAUNCHER");

    /** JVM options Maven starts with: {@code .mvn/jvm.config}, then {@code MAVEN_OPTS} as Maven will see it. */
    List<String> jvmOptions() {
        List<String> out = new ArrayList<>();
        Path jc = mvnDir == null ? null : mvnDir.resolve("jvm.config");
        if (jc != null && Files.isRegularFile(jc)) {
            try {
                // several options may share a line here, unlike in maven.config
                for (String line : Files.readAllLines(jc, StandardCharsets.UTF_8)) {
                    if (!line.strip().startsWith("#")) out.addAll(splitCommandLine(line));
                }
            } catch (IOException | RuntimeException e) {
                // unreadable: Maven will say so itself
            }
        }
        out.addAll(splitCommandLine(env("MAVEN_OPTS")));
        return out;
    }

    /** Every argument Maven gets: {@code .mvn/maven.config} and {@code MAVEN_ARGS} (Maven reads them itself), then jnav's. */
    List<String> allArgs() {
        List<String> all = new ArrayList<>(readTokens(mavenConfigFile));
        all.addAll(envTokens);
        all.addAll(args());
        return all;
    }

    /** {@code -Denv.X=...} given to Maven anywhere: Maven then resolves {@code ${env.X}} from it. */
    private Set<String> envProperties() {
        Set<String> out = new HashSet<>();
        List<String> all = allArgs();
        for (int i = 0; i < all.size(); i++) {
            String t = all.get(i);
            if (t.equals("-D") && i + 1 < all.size()) t = "-D" + all.get(i + 1);
            if (t.startsWith("-Denv.")) {
                int eq = t.indexOf('=');
                out.add((eq < 0 ? t.substring(6) : t.substring(6, eq)).toUpperCase(Locale.ROOT));
            }
        }
        return out;
    }

    /** Whether Maven will be able to resolve {@code ${env.name}}. */
    private boolean envResolves(String name, Set<String> props) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (SET_BY_MVN.contains(upper) || props.contains(upper)) return true;
        if (upper.equals("JAVA_HOME") && Proc.needsJavaHome()) return true; // jnav sets it for Maven
        return env(name) != null;
    }

    /** {@code ${env.X}} referenced by the settings files (outside XML comments), by file. */
    Map<String, List<String>> referencedEnv() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        Value g = globalSettings();
        for (Value f : g == null ? List.of(settings()) : List.of(settings(), g)) {
            List<String> names = envNames(openable(f));
            if (!names.isEmpty()) out.put(f.value(), names);
        }
        return out;
    }

    private static List<String> envNames(Path settings) {
        if (!isFile(settings)) return List.of();
        String text;
        try {
            text = new String(Files.readAllBytes(settings), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        Matcher m = ENV_REF.matcher(XML_COMMENT.matcher(text).replaceAll(""));
        while (m.find()) if (!names.contains(m.group(1))) names.add(m.group(1));
        return names;
    }

    /** {@code ${env.X}} used in the settings files that nothing sets for Maven, by file. */
    public Map<String, List<String>> missingEnv() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        Set<String> props = envProperties();
        referencedEnv().forEach((file, names) -> {
            List<String> missing = names.stream().filter(n -> !envResolves(n, props)).toList();
            if (!missing.isEmpty()) out.put(file, missing);
        });
        return out;
    }

    /** MAVEN_SKIP_RC is set for Maven's process (in the environment, by IDEA or jnav): the mvn script skips rc files. */
    private boolean rcSkipped() {
        String v = System.getenv("MAVEN_SKIP_RC");
        if (v != null && !v.isEmpty()) return true;
        if (idea != null && idea.runnerEnv() != null) {
            String i = idea.runnerEnv().get("MAVEN_SKIP_RC");
            if (i != null && !i.isEmpty()) return true;
        }
        Map<String, String> c = config.entry().env();
        return c != null && c.get("MAVEN_SKIP_RC") != null && !c.get("MAVEN_SKIP_RC").isEmpty();
    }

    /** Where Maven's environment can be set, for messages. */
    static String whereToSetEnv() {
        return Dirs.isWindows()
                ? "as a Windows user environment variable (then restart the agent) or in %USERPROFILE%\\mavenrc_pre.cmd (`set NAME=value`)"
                : "in the environment the agent starts with or in ~/.mavenrc (`export NAME=value`)";
    }

    /** Version of maven-dependency-plugin set with {@code jnav maven --plugin-version}, or null. */
    public String pluginVersion() {
        return config.entry().pluginVersion();
    }

    /** The user allowed {@code mvn compile} when Maven cannot resolve modules otherwise (Maven older than 3.9). */
    public boolean compileAllowed() {
        return Boolean.TRUE.equals(config.entry().compile());
    }

    // ---- Maven installation ----------------------------------------------------------------------------

    /**
     * Ways to start Maven, in order of preference: the home set with {@code jnav maven --home} (only that);
     * otherwise a custom Maven chosen in IDEA, the project's mvnw, mvn on PATH, Maven bundled with IDEA.
     */
    public List<Launcher> launchers() {
        if (launchers != null) return launchers;
        List<Launcher> out = new ArrayList<>();
        MavenConfig.Entry c = config.entry();
        Path explicit = c.home() == null ? null : toPath(abs(c.home()));
        if (c.home() != null) {
            if (explicit != null) out.add(new Launcher("Maven " + explicit + " (jnav maven)", explicit, Launcher.Kind.EXPLICIT));
            launchers = List.copyOf(out);
            return launchers;
        }
        Path custom = customHome();
        if (custom != null) out.add(new Launcher("Maven " + custom + " (" + ideaSource() + ")", custom, Launcher.Kind.IDEA_CUSTOM));
        if (NetworkPaths.isFile(root.resolve(Dirs.isWindows() ? "mvnw.cmd" : "mvnw"))) {
            out.add(new Launcher("project wrapper mvnw", null, Launcher.Kind.WRAPPER));
        }
        Path onPath = Proc.findOnPath(Dirs.isWindows() ? List.of(WIN_TOOL, "mvn.bat", "mvn.exe") : List.of("mvn"));
        if (onPath != null) out.add(new Launcher("mvn on PATH (" + onPath + ")", mavenHomeOf(onPath), Launcher.Kind.PATH));
        List<Path> bundled = IdeaMaven.bundledHomes();
        if (!bundled.isEmpty()) {
            out.add(new Launcher("Maven bundled with IntelliJ IDEA (" + bundled.get(0) + ")", bundled.get(0), Launcher.Kind.IDEA_BUNDLED));
        }
        launchers = List.copyOf(out);
        return launchers;
    }

    /** The custom Maven installation chosen in IDEA, or null. It may not exist. */
    private Value ideaHome() {
        if (idea == null || !"CUSTOM".equals(idea.homeType()) || idea.customHome() == null) return null;
        return new Value(idea.customHome(), ideaSource());
    }

    /** {@link #ideaHome} if it exists and may be opened. */
    private Path customHome() {
        Value chosen = ideaHome();
        Path home = chosen == null ? null : openable(chosen);
        return home != null && isFile(home.resolve("bin").resolve(Dirs.isWindows() ? WIN_TOOL : "mvn")) ? home : null;
    }

    /** {@code <home>/bin/mvn} found on PATH → home, following a symlink (e.g. Homebrew); null if not a Maven layout. */
    private static Path mavenHomeOf(Path mvn) {
        try {
            Path real = mvn.toRealPath();
            Path home = real.getParent() == null ? null : real.getParent().getParent();
            return home != null && Files.isDirectory(home.resolve("conf")) ? home : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Command for a launcher. */
    public List<String> command(Launcher l) {
        List<String> cmd = new ArrayList<>();
        if (Dirs.isWindows()) {
            cmd.add(Proc.cmdExe());
            cmd.add("/c");
            // ".\" because cmd may be told not to look in the current directory (NoDefaultCurrentDirectoryInExePath)
            cmd.add(l.wrapper() ? ".\\mvnw.cmd" : "mvn");
        } else if (l.wrapper()) {
            cmd.add("sh");
            cmd.add("mvnw");
        } else if (l.byPath()) {
            // through sh: the script of an unpacked or IDE-bundled Maven may lack the executable bit
            cmd.add("sh");
            cmd.add(l.binDir().resolve("mvn").toString());
        } else {
            cmd.add("mvn");
        }
        return cmd;
    }

    /** Extra environment for a launcher's process. */
    public Map<String, String> environment(Launcher l) {
        Map<String, String> env = new LinkedHashMap<>();
        extraEnv().forEach((k, v) -> env.put(k, v.value()));
        if (Dirs.isWindows() && l.byPath()) {
            String path = System.getenv("PATH");
            if (path == null) path = System.getenv("Path");
            env.put("PATH", l.binDir() + (path == null ? "" : File.pathSeparator + path));
        }
        // MAVEN_ARGS comes before our arguments on Maven's command line, and the first -s wins: drop the
        // settings options there when jnav passes its own, so what `jnav status` shows is what Maven uses.
        if ((passSettings() && envArgs.containsKey("settings")) || (config.entry().globalSettings() != null && envArgs.containsKey("globalSettings"))) {
            env.put("MAVEN_ARGS", String.join(" ", withoutSettings(envTokens).stream().map(MavenSetup::quote).toList()));
        }
        return env;
    }

    static List<String> withoutSettings(List<String> tokens) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            if (t.equals("-s") || t.equals("--settings") || t.equals("-gs") || t.equals("--global-settings")) {
                i++;
                continue;
            }
            if (t.startsWith("--settings=") || t.startsWith("--global-settings=")) continue;
            out.add(t);
        }
        return out;
    }

    private static String quote(String s) {
        return s.contains(" ") ? "\"" + s + "\"" : s;
    }

    // ---- cache key, report -----------------------------------------------------------------------------

    /**
     * Hash of everything that changes how Maven resolves this build. Paths inside the build are written relative to
     * it, so a copy of the build elsewhere (a git worktree) gets the same fingerprint and shares the cached list;
     * paths outside stay absolute.
     */
    public String fingerprint() {
        Hashing h = new Hashing();
        if (ownSettings != null) { // tried when the project's file fails
            Value other = otherSettings();
            h.add(portable("other=" + other.value())).add(content(openable(other)));
            envNames(openable(other)).forEach(n -> h.add(portable("${env." + n + "}=" + env(n))));
        }
        Value s = settings();
        h.add(portable("settings=" + s.value()));
        h.add(content(openable(s)));
        Value g = globalSettings();
        if (g != null) {
            h.add(portable("global=" + g.value()));
            h.add(content(openable(g)));
        }
        h.add(portable("repo=" + localRepo().value()));
        h.add(portable("args=" + String.join("\u0000", args())));
        h.add(portable("mvn=" + mvnDir));
        h.add(content(mavenConfigFile));
        Path extensions = mvnDir == null ? null : mvnDir.resolve("extensions.xml");
        h.add(content(extensions != null && NetworkPaths.isFile(extensions) ? extensions : null));
        h.add(portable("MAVEN_ARGS=" + String.join("\u0000", envTokens)));
        for (Path rc : MavenRc.files(rcSkipped())) h.add(portable("rc=" + rc)).add(content(rc));
        // A variable the settings use may come from the system environment: setting it must re-resolve.
        referencedEnv().values().forEach(names -> names.forEach(n -> h.add(portable("${env." + n + "}=" + env(n)))));
        extraEnv().forEach((k, v) -> h.add(portable("env=" + k + "=" + v.value())));
        h.add("plugin=" + pluginVersion());
        h.add("compile=" + compileAllowed());
        // A different Maven can resolve differently (e.g. Maven 3.9+ resolves modules without building them).
        Value ideaHome = ideaHome();
        h.add(portable("home=" + config.entry().home() + "|"
                + (ideaHome != null && notOpened(ideaHome) ? ideaHome.value() : customHome())));
        return h.hex();
    }

    private String portable(String s) {
        return PathText.replaceRoot(s, root, "<root>");
    }

    /** Lines for {@code jnav status} and {@code jnav trust}: what Maven runs with and why. */
    public List<String> describe() {
        List<String> out = new ArrayList<>();
        List<Launcher> ls = launchers();
        out.add("Maven: " + (ls.isEmpty() ? "NOT FOUND (no mvnw, no mvn on PATH; set one: jnav maven \"" + root + "\" --home <Maven directory>)"
                : ls.get(0).label() + (ls.size() > 1 ? "; if it cannot start: " + String.join(", ",
                        ls.subList(1, ls.size()).stream().map(Launcher::label).toList()) : "")));
        Value ideaHome = ideaHome();
        if (ideaHome != null && notOpened(ideaHome)) {
            out.add("Maven chosen in IDEA: " + ideaHome.value() + " (" + ideaHome.source() + ")" + NOT_OPENED);
        }
        Value s = settings();
        out.add("settings.xml: " + s.value() + " (" + s.source() + ")" + state(s)
                + (ownSettings == null ? "" : "; if Maven fails with it: " + otherSettings().value()
                        + "; to use another one: jnav maven \"" + root + "\" --settings <file>"));
        Value g = globalSettings();
        if (g != null) out.add("global settings.xml: " + g.value() + " (" + g.source() + ")" + state(g));
        Value r = localRepo();
        out.add("local repository: " + r.value() + " (" + r.source() + ")");
        MavenConfig.Entry c = config.entry();
        if (c.args() != null && !c.args().isEmpty()) {
            out.add("extra arguments: " + String.join(" ", c.args().stream().map(Proc::masked).toList()) + " (jnav maven)");
        }
        if (pluginVersion() != null) out.add("maven-dependency-plugin: " + pluginVersion() + " (jnav maven)");
        if (compileAllowed()) out.add("mvn compile allowed for dependencies between modules (jnav maven)");
        Map<String, List<String>> bySource = new LinkedHashMap<>();
        extraEnv().forEach((k, v) -> bySource.computeIfAbsent(v.source(), x -> new ArrayList<>()).add(k));
        bySource.forEach((src, names) -> out.add("environment variables: " + String.join(", ", names) + " (" + src + ")"));
        List<String> props = ideaProperties();
        if (!props.isEmpty()) {
            out.add("Maven properties: " + String.join(", ", props.stream().map(p -> p.contains("=") ? p.substring(0, p.indexOf('=')) : p).toList())
                    + " (IntelliJ IDEA settings in " + idea.ideaDir() + ")");
        }
        List<String> rcs = MavenRc.files(rcSkipped()).stream().filter(Files::isRegularFile).map(Path::toString).toList();
        if (!rcs.isEmpty()) out.add("read by mvn before start: " + String.join(", ", rcs));
        Path ignored = MavenRc.ignoredUnixRcOnWindows();
        if (ignored != null && rcs.isEmpty()) {
            out.add(ignored + " is NOT read by mvn.cmd on Windows: put `set NAME=value` lines into %USERPROFILE%\\mavenrc_pre.cmd");
        }
        missingEnv().forEach((file, names) -> out.add(file + " uses " + String.join(", ", names.stream().map(n -> "${env." + n + "}").toList())
                + ": NOT SET for Maven started by jnav"));
        return out;
    }

    private static final String NOT_OPENED = " - not opened: a network path set by the project, which is not trusted";

    /** What to add to a settings file in a report when Maven will not simply read it. */
    private String state(Value settings) {
        if (notOpened(settings)) return NOT_OPENED;
        if (isFile(settings.path())) return "";
        return settings.source().equals("Maven default") ? " - not present" : " - FILE DOES NOT EXIST";
    }

    private String ideaSource() {
        return "IntelliJ IDEA settings in " + idea.ideaDir();
    }

    private String rel(Path p) {
        if (p == null) return "";
        try {
            Path r = root.relativize(p);
            return r.toString().startsWith("..") ? p.toString() : r.toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return p.toString();
        }
    }

    private String abs(String p) {
        Path x = toPath(p);
        if (x == null) return p;
        return (x.isAbsolute() ? x : root.resolve(x)).normalize().toString();
    }

    static Path toPath(String s) {
        if (s == null) return null;
        try {
            return Path.of(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isFile(Path p) {
        return p != null && Files.isRegularFile(p);
    }

    private static byte[] content(Path f) {
        try {
            return isFile(f) ? Files.readAllBytes(f) : new byte[0];
        } catch (IOException | RuntimeException e) {
            return "<unreadable>".getBytes(StandardCharsets.UTF_8);
        }
    }

    // ---- parsing ---------------------------------------------------------------------------------------

    /** Like Maven: the nearest {@code .mvn/} at or above the build root. */
    static Path findMvnDir(Path root) {
        for (Path d = root; d != null; d = d.getParent()) {
            if (NetworkPaths.isDirectory(d.resolve(".mvn"))) return d.resolve(".mvn");
        }
        return null;
    }

    /**
     * Arguments of {@code .mvn/maven.config}. Maven 3.9+ reads each line as one argument ({@code -s} and the
     * path on two lines); older Maven split lines at spaces, so {@code -s path} on one line is also accepted.
     */
    static List<String> readTokens(Path f) {
        if (f == null) return List.of();
        try {
            List<String> out = new ArrayList<>();
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) continue;
                Matcher m = OPTION_WITH_VALUE.matcher(t);
                if (m.matches()) {
                    out.add(m.group(1));
                    out.add(stripQuotes(m.group(2).strip()));
                } else {
                    out.add(stripQuotes(t));
                }
            }
            return out;
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot read " + f, e);
            return List.of();
        }
    }

    /** Splits a command line like a shell does for simple cases: spaces separate, quotes group. */
    static List<String> splitCommandLine(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        boolean any = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
                else cur.append(ch);
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                any = true;
            } else if (Character.isWhitespace(ch)) {
                if (any || cur.length() > 0) out.add(cur.toString());
                cur.setLength(0);
                any = false;
            } else {
                cur.append(ch);
            }
        }
        if (any || cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private static String stripQuotes(String s) {
        return s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))
                ? s.substring(1, s.length() - 1) : s;
    }

    /**
     * Settings files and the local repository from Maven arguments; relative paths are resolved against
     * the build root, which is Maven's working directory.
     */
    static Map<String, String> parseArgs(List<String> tokens, Path cwd) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            String next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
            if ((t.equals("-s") || t.equals("--settings")) && next != null) {
                out.putIfAbsent("settings", resolve(cwd, next));
                i++;
            } else if (t.startsWith("--settings=")) {
                out.putIfAbsent("settings", resolve(cwd, t.substring("--settings=".length())));
            } else if ((t.equals("-gs") || t.equals("--global-settings")) && next != null) {
                out.putIfAbsent("globalSettings", resolve(cwd, next));
                i++;
            } else if (t.startsWith("--global-settings=")) {
                out.putIfAbsent("globalSettings", resolve(cwd, t.substring("--global-settings=".length())));
            } else if (t.startsWith("-Dmaven.repo.local=")) {
                out.put("repo", resolve(cwd, t.substring("-Dmaven.repo.local=".length())));
            } else if (t.equals("-D") && next != null && next.startsWith("maven.repo.local=")) {
                out.put("repo", resolve(cwd, next.substring("maven.repo.local=".length())));
                i++;
            }
        }
        return out;
    }

    private static String resolve(Path cwd, String p) {
        String s = stripQuotes(p).replace("${user.home}", Dirs.home().toString());
        Path x = toPath(s);
        if (x == null) return s;
        return (x.isAbsolute() ? x : cwd.resolve(x)).normalize().toString();
    }

    static String localRepositoryOf(Path settings) {
        return localRepositoryOf(settings, System::getenv);
    }

    /** {@code <localRepository>} of a settings file, with {@code ${user.home}} and {@code ${env.X}} expanded. */
    static String localRepositoryOf(Path settings, Function<String, String> env) {
        if (!isFile(settings)) return null;
        try {
            Element root = MavenTarget.parse(settings).getDocumentElement();
            for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element e && "localRepository".equals(e.getTagName())) {
                    String v = e.getTextContent().trim().replace("${user.home}", Dirs.home().toString());
                    Matcher m = Pattern.compile("\\$\\{env\\.([^}]+)}").matcher(v);
                    StringBuilder sb = new StringBuilder();
                    while (m.find()) {
                        String ev = env.apply(m.group(1));
                        m.appendReplacement(sb, Matcher.quoteReplacement(ev != null ? ev : m.group()));
                    }
                    m.appendTail(sb);
                    v = sb.toString();
                    // $X / %X% left from rc files are not known values: do not guess a path
                    if (v.isEmpty() || v.contains("$") || v.contains("%")) return null;
                    Path p = toPath(v);
                    return p == null ? null : p.normalize().toString();
                }
            }
        } catch (Exception e) {
            Log.warn("cannot read " + settings, e);
        }
        return null;
    }
}
