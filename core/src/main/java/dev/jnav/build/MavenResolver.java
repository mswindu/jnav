package dev.jnav.build;

import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Log;
import dev.jnav.util.Proc;
import dev.jnav.util.Text;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves a Maven build's dependencies with jnav's own Maven extension ({@link MavenProbe}): one Maven run, no plugin,
 * sibling modules need not be installed. When this Maven does not load it or the extension fails inside it, falls back
 * to maven-dependency-plugin (list + sources), described below.
 *
 * <p>Modules that depend on sibling modules of the same build cannot be resolved by the plugin before the siblings are
 * installed. Instead of building them, jnav reads the module graph with {@code dependency:tree} (it needs
 * POMs only) and puts empty stand-ins for the sibling jars into a jnav-owned repository chained behind the
 * local one ({@code maven.repo.local.tail}, Maven 3.9+); the siblings' POMs, and so their dependencies,
 * come from the build itself. {@code mvn compile} is used only if the user allowed it.
 */
public final class MavenResolver {
    static final String PLUGIN_GA = "org.apache.maven.plugins:maven-dependency-plugin";
    static final String DEFAULT_PLUGIN_VERSION = "3.8.1";
    /** Plugin "version" meaning: let Maven choose (the project's pluginManagement or Maven's default). */
    static final String PROJECT_PLUGIN_VERSION = "";
    private static final Duration TIMEOUT = Duration.ofMinutes(20);
    /**
     * Turns off the extension of Develocity, under its new and its old name: it may be set up to send a report of every
     * build. Not {@code develocity.scan.disabled}, with which it still contacts its server.
     */
    private static final List<String> NO_BUILD_SCAN = List.of("-Ddevelocity.enabled=false", "-Dgradle.enterprise.enabled=false");
    private static final Set<String> SCOPES = Set.of("compile", "provided", "runtime", "test", "system", "import");
    private static final Pattern FAILED_PROJECT = Pattern.compile("Failed to execute goal(?: .*?)? on project ([^:\\s]+): (.*)");
    private static final Pattern FOR_PROJECT = Pattern.compile("(?:for|on) project \\S+?:\\s");
    /** An empty zip: what a stand-in jar of a sibling module contains. */
    private static final byte[] EMPTY_ZIP = {'P', 'K', 5, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};

    private MavenResolver() {}

    public static ResolvedBuild resolve(BuildRoot root, String key, Path workDir) throws IOException {
        MavenSetup setup = MavenSetup.detect(root.dir());
        Resolved first = resolve(root, key, workDir, setup);
        // The project's file was jnav's idea, not the user's: whatever goes wrong with it, the usual settings get their turn.
        MavenSetup usual = first.ok() ? null : setup.withoutOwnSettings();
        if (usual == null) return first.build();
        String own = setup.settings().value();
        String other = usual.settings().value();
        Log.info("maven: failed with " + own + " in " + root.dir() + ", trying " + other);
        Resolved second = resolve(root, key, workDir.resolve("usual-settings"), usual);
        if (second.ok() || second.build().artifacts().size() > first.build().artifacts().size()) {
            return second.build().withNote("used settings.xml " + other + ": Maven failed with the project's own " + own);
        }
        if (first.build().hint() == null) return first.build();
        return first.build().withHint("Maven failed both with the project's " + own + " and with " + other
                + ". With the project's file: " + first.build().hint());
    }

    /** {@code ok}: Maven succeeded; a build may have a list without that, with gaps. */
    private record Resolved(ResolvedBuild build, boolean ok) {}

    private static Resolved resolve(BuildRoot root, String key, Path workDir, MavenSetup setup) throws IOException {
        Files.createDirectories(workDir);
        Runner run = new Runner(root.dir(), setup, workDir);
        List<String> notes = new ArrayList<>();

        Attempt first = run.probe(List.of(), "maven.log");
        String noAnswer = noAnswer(first);
        boolean probed = noAnswer == null;
        if (!probed) {
            Log.info("maven: jnav's Maven extension " + noAnswer + ", using maven-dependency-plugin in " + root.dir());
            notes.add("jnav's Maven extension " + noAnswer + "; used maven-dependency-plugin");
            first = run.list(List.of(), false, "maven-plugin.log");
        }
        Force force = first.result.timedOut() ? Force.NO : shouldForceUpdates(first.result.output(), setup, root.dir());
        if (force == Force.YES) {
            // Maven would answer from its record of the failure for a day: ask the repositories again, once. Done before
            // the retries for sibling modules: the markers it renews would make those fail the same way.
            Log.info("maven: a failed download was remembered by Maven, retrying with -U in " + root.dir());
            Attempt forced = probed ? run.probe(List.of("-U"), "maven-update.log") : run.list(List.of("-U"), false, "maven-update.log");
            if (!forced.result.ok() || MavenErrors.cachedFailure(forced.result.output())) {
                rememberForced(root.dir(), first.result.output(), setup); // it did not help: not again today
            }
            int more = forced.res.artifacts().size() - first.res.artifacts().size();
            if (more > 0 || more == 0 && forced.result.ok()) {
                first = forced;
                notes.add("Maven had remembered a failed download; jnav ran it again with -U (forced update check)");
            }
        }
        // The extension never needs sibling modules installed: only the plugin does.
        SiblingRetry retry = probed ? new SiblingRetry(first, null) : withSiblingModules(run, first, notes);
        Attempt a = retry.attempt();
        String hint = retry.hint();

        Resolution res = a.res;
        for (String f : a.failures) res.failure(f);
        String error = null;
        List<Artifact> artifacts = res.artifacts();
        if (hint == null && (!a.result.ok() || !res.failures.isEmpty())) hint = MavenErrors.hint(a.result.output(), setup);
        if (force == Force.RECENTLY && MavenErrors.cachedFailure(a.result.output())) {
            String why = "Maven remembers that these downloads failed and does not try again until a day has passed; jnav "
                    + "already retried with -U today. To try now, ask the user to run once: mvn -U dependency:resolve in " + root.dir();
            hint = hint == null ? why : hint + ". " + why;
        }
        if (!a.result.ok() && artifacts.isEmpty()) {
            // With a hint the raw text is only evidence: keep it short so the hint stays visible.
            String s = MavenErrors.summary(a.result.output(), hint != null ? 200 : 400);
            error = run.notStartedNote() + (s.isEmpty() ? "exit code " + a.result.exitCode() : s);
        } else if (!a.result.ok() && !probed && res.failures.isEmpty()) {
            // Maven broke off (out of memory, killed) without naming a module: the list it left has gaps. The extension
            // writes its list whole or not at all.
            String s = MavenErrors.summary(a.result.output(), 400);
            res.failure("Maven finished with errors: " + (s.isEmpty() ? "exit code " + a.result.exitCode() : s));
        }
        notes.add(probed ? "ran " + run.launcherLabel() + " with jnav's Maven extension (no plugin ran, no module was built)"
                : "ran " + run.launcherLabel() + ", maven-dependency-plugin " + run.pluginLabel());
        if (!probed) { // the plugin does not say which modules there are, nor which one a line is of
            for (String folder : BuildDiscovery.modules(root.dir())) {
                Path dir = root.dir().resolve(folder);
                res.module(dir.toString()).pom = dir.resolve("pom.xml");
            }
        }
        MavenTarget.read(res.modules, setup.localRepo().path());
        List<ResolvedBuild.Module> modules = res.modules(root.dir());
        return new Resolved(new ResolvedBuild(root.dir().toString(), key, System.currentTimeMillis(), artifacts, res.failures, error,
                notes, ResolvedBuild.lowestRelease(modules), hint, null, false, modules, List.of()), a.result.ok());
    }

    /** A retry with {@code -U} is not repeated for the same failures sooner than this (a partial list is retried every 30 min). */
    static final long FORCE_AGAIN_MS = 24 * 3600_000L;

    /**
     * Whether to run Maven again with {@code -U}: it remembered failed downloads of artifacts that are not modules of
     * this build (an uninstalled sibling is handled by the stand-ins; modules are matched by artifactId only) and
     * nothing makes {@code -U} pointless. {@link Force#RECENTLY}: a forced run for the same failures and setup did not
     * help within a day (an artifact that really does not exist would double every retry of a partial list).
     */
    enum Force { YES, NO, RECENTLY }

    static Force shouldForceUpdates(String output, MavenSetup setup, Path root) {
        if (!MavenErrors.cachedFailure(output) || MavenErrors.updatesForcedOrImpossible(setup.allArgs())) return Force.NO;
        Set<String> failed = MavenErrors.cachedFailureArtifacts(output);
        Set<String> modules = MavenTarget.moduleArtifactIds(root);
        if (!failed.isEmpty() && failed.stream().allMatch(ga -> modules.contains(ga.substring(ga.indexOf(':') + 1)))) return Force.NO;
        try {
            Path f = forcedFile(root, output, setup);
            boolean recent = Files.isRegularFile(f) && System.currentTimeMillis() - Files.getLastModifiedTime(f).toMillis() <= FORCE_AGAIN_MS;
            return recent ? Force.RECENTLY : Force.YES;
        } catch (IOException e) {
            return Force.YES;
        }
    }

    /** Per build, failed artifacts and Maven setup: fixed settings or credentials may well make -U work today. */
    private static Path forcedFile(Path root, String output, MavenSetup setup) {
        String id = root.toAbsolutePath().normalize() + "|" + MavenErrors.cachedFailureArtifacts(output) + "|" + setup.fingerprint();
        return ClasspathCache.dir().resolve("maven-forced-" + Hashing.of(id) + ".txt");
    }

    private static void rememberForced(Path root, String output, MavenSetup setup) {
        try {
            Path f = forcedFile(root, output, setup);
            Files.createDirectories(f.getParent());
            Files.writeString(f, String.valueOf(System.currentTimeMillis()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            Log.warn("cannot remember the -U retry for " + root, e);
        }
    }

    /**
     * Why a run with jnav's extension calls for maven-dependency-plugin instead, or null when its answer stands: a list,
     * or a failure the plugin would share (Maven could not read the projects, or ran out of time: not twice).
     */
    private static String noAnswer(Attempt a) {
        if (a.result.timedOut()) return null;
        return switch (a.probe().state()) {
            case DONE -> null;
            case CRASHED -> "failed inside this Maven: " + Text.oneLine(a.probe().crash(), 200);
            case PROJECTS_UNREAD -> a.result.ok() ? "left its answer unfinished" : null;
            case NOT_LOADED -> a.result.ok() ? "was not loaded by this Maven"
                    : "gave no answer (Maven exited with code " + a.result.exitCode() + " before loading it)";
        };
    }

    /** {@code probe}: how far jnav's extension got, for a run with it; null for a run of the plugin. */
    private record Attempt(Proc.Result result, Resolution res, List<String> failures, MavenProbe.Output probe) {}

    /** The best attempt, and a hint when dependencies of sibling modules are still missing (else null). */
    private record SiblingRetry(Attempt attempt, String hint) {}

    /**
     * When the first attempt failed because modules of the build depend on each other, retries with empty stand-in jars
     * for the sibling modules (Maven 3.9+), then, if the user allowed it, with the compile phase. Adds a note to
     * {@code notes} for what a retry changed.
     */
    private static SiblingRetry withSiblingModules(Runner run, Attempt first, List<String> notes) throws IOException {
        Path dir = run.dir;
        // dependency:tree costs one more Maven run: only when the build has several modules and the error
        // names one of them (a missing external artifact is not something stand-ins can fix).
        if (!first.result.output().contains("Could not resolve dependencies") || !mentionsModule(first.result.output(), dir)) {
            return new SiblingRetry(first, null);
        }
        Tree tree = run.tree();
        Set<String> siblings = tree == null ? Set.of() : tree.siblingDeps();
        if (siblings.isEmpty() || !mentionsAny(first.result.output(), tree.siblingGa())) return new SiblingRetry(first, null);

        Attempt best = first;
        Path tail = run.work.resolve("reactor-stand-ins");
        writeStandIns(tree, tail);
        Log.info("maven: dependencies between modules, retrying with stand-ins for " + siblings + " in " + dir);
        Attempt withStandIns = run.list(List.of("-Dmaven.repo.local.tail=" + tail), false, "maven-modules.log", tail);
        if (withStandIns.res.artifacts().size() >= best.res.artifacts().size()) {
            best = withStandIns;
            if (!mentionsAny(withStandIns.result.output(), tree.siblingGa())) {
                notes.add("dependencies between modules were read from the modules' POMs (nothing was built)");
            }
        }
        if (!mentionsAny(best.result.output(), tree.siblingGa())) return new SiblingRetry(best, null);

        String missing = "modules depend on sibling modules that are not installed, and jnav could not read them "
                + "without building them (this needs Maven 3.9+): dependencies of those modules are missing. Ask the user "
                + "to use Maven 3.9+ (e.g. in .mvn/wrapper/maven-wrapper.properties) or to run `mvn install` once";
        if (!run.setup.compileAllowed()) {
            return new SiblingRetry(best, missing + ", or to allow jnav to compile: jnav maven \"" + dir + "\" --compile");
        }
        Log.info("maven: retrying with the compile phase in " + dir);
        Attempt compiled = run.list(List.of(), true, "maven-compile.log");
        if (compiled.res.artifacts().size() >= best.res.artifacts().size()) {
            best = compiled;
            notes.add("modules were compiled (mvn compile) to resolve dependencies between them; target/ was updated");
        }
        String hint = mentionsAny(compiled.result.output(), tree.siblingGa())
                ? missing + ". `mvn compile` was tried and failed: " + MavenErrors.summary(compiled.result.output(), 300)
                : null;
        return new SiblingRetry(best, hint);
    }

    /** Starts Maven, falling back to the next Maven installation or plugin version when one cannot be used. */
    static final class Runner {
        private final Path dir;
        private final MavenSetup setup;
        private final Path work;
        private final List<MavenSetup.Launcher> launchers;
        private final List<String> versions;
        private int launcher;
        private int version;
        private final List<String> notStarted = new ArrayList<>();
        /** A plugin version was passed over because a repository could not be reached. */
        private boolean networkDown;

        Runner(Path dir, MavenSetup setup, Path work) {
            this(dir, setup, work, setup.launchers());
        }

        Runner(Path dir, MavenSetup setup, Path work, List<MavenSetup.Launcher> launchers) {
            this.dir = dir;
            this.setup = setup;
            this.work = work;
            this.launchers = launchers;
            this.versions = pluginVersions(setup, dir);
        }

        Attempt list(List<String> extra, boolean compile, String log) throws IOException {
            return list(extra, compile, log, null);
        }

        Attempt list(List<String> extra, boolean compile, String log, Path ignoreUnder) throws IOException {
            Path outFile = work.resolve("deps.txt");
            Proc.Result r = run(p -> {
                List<String> goals = new ArrayList<>(extra);
                if (compile) goals.addAll(List.of("-DskipTests", "compile"));
                goals.addAll(List.of(p + "list", p + "sources",
                        "-DoutputAbsoluteArtifactFilename=true",
                        "-DoutputFile=" + outFile,
                        "-DappendOutput=true"));
                return goals;
            }, outFile, log, true);
            Resolution res = new Resolution();
            res.ignoreUnder = ignoreUnder;
            if (Files.isRegularFile(outFile)) parse(Files.readAllLines(outFile, StandardCharsets.UTF_8), res);
            List<String> failures = new ArrayList<>();
            for (String line : Text.lines(r.output())) {
                Matcher m = FAILED_PROJECT.matcher(line);
                if (m.find()) failures.add("module " + m.group(1) + ": " + Text.oneLine(m.group(2), 300));
            }
            if (r.timedOut()) failures.add("Maven timed out after " + TIMEOUT.toMinutes() + " min");
            return new Attempt(r, res, failures, null);
        }

        /** Resolution through jnav's Maven extension: one run of the {@code validate} phase with no plugin in it. */
        Attempt probe(List<String> extra, String log) throws IOException {
            Path outFile = work.resolve("probe.tsv");
            Path jar;
            try {
                jar = MavenProbe.jar();
            } catch (IOException e) {
                Log.warn("maven: cannot prepare jnav's Maven extension", e);
                return new Attempt(new Proc.Result(-1, false, ""), new Resolution(), List.of(),
                        new MavenProbe.Output(MavenProbe.State.CRASHED, "cannot prepare it: " + e.getMessage()));
            }
            Proc.Result r = run(p -> {
                List<String> args = new ArrayList<>(extra);
                args.addAll(MavenProbe.args(jar, outFile, setup.allArgs(), setup.jvmOptions()));
                return args;
            }, outFile, log, false);
            Resolution res = new Resolution();
            List<String> failures = new ArrayList<>();
            MavenProbe.Output probe = MavenProbe.parse(outFile, res, failures);
            deleteAnswer(outFile);
            if (r.timedOut()) failures.add("Maven timed out after " + TIMEOUT.toMinutes() + " min");
            return new Attempt(r, res, failures, probe);
        }

        /** The errors in it may hold credentials of repository URLs; what jnav needs was read. */
        private static void deleteAnswer(Path outFile) {
            try {
                Files.deleteIfExists(outFile);
            } catch (IOException e) {
                Log.warn("cannot delete " + outFile, e);
            }
        }

        /** The module graph from POMs only, or null if Maven could not produce it. */
        Tree tree() throws IOException {
            Path outFile = work.resolve("tree.txt");
            run(p -> List.of(p + "tree", "-DoutputFile=" + outFile, "-DappendOutput=true"), outFile, "maven-tree.log", true);
            if (!Files.isRegularFile(outFile)) return null;
            return parseTree(Files.readAllLines(outFile, StandardCharsets.UTF_8));
        }

        /** {@code plugin}: the run uses maven-dependency-plugin, whose versions are tried in turn. */
        private Proc.Result run(Function<String, List<String>> goals, Path outFile, String log, boolean plugin) throws IOException {
            if (launchers.isEmpty()) {
                throw new IOException("Maven not found: no mvnw in " + dir + ", no mvn on PATH, no IntelliJ IDEA with bundled Maven."
                        + " Ask the user to install Maven or to run: jnav maven \"" + dir + "\" --home <Maven directory>");
            }
            while (true) {
                MavenSetup.Launcher l = launchers.get(launcher);
                String v = versions.get(version);
                Files.deleteIfExists(outFile);
                List<String> cmd = setup.command(l);
                cmd.addAll(List.of("-B", "-q", "-fae"));
                List<String> mavenArgs = new ArrayList<>(setup.args());
                mavenArgs.addAll(NO_BUILD_SCAN);
                mavenArgs.addAll(goals.apply(v.isEmpty() ? PLUGIN_GA + ":" : PLUGIN_GA + ":" + v + ":"));
                for (String a : mavenArgs) {
                    String safe = Dirs.isWindows() ? Proc.forCmd(a) : a;
                    if (safe != null) cmd.add(safe);
                    else Log.warn("maven: argument not passed (contains '\"' or '%', which cmd.exe cannot take safely): "
                            + Proc.masked(a), null);
                }
                Proc.Result r;
                try {
                    r = Proc.run(cmd, dir, work.resolve(log), TIMEOUT, setup.environment(l));
                } catch (IOException e) {
                    // the process could not be created at all (no such file, permission denied)
                    r = new Proc.Result(-1, false, String.valueOf(e.getMessage()));
                }
                if (MavenErrors.notStarted(r) && !Files.isRegularFile(outFile) && !l.explicit() && launcher + 1 < launchers.size()) {
                    String why = MavenErrors.summary(r.output(), 200);
                    Log.info("maven: " + l.label() + " did not start (" + why + "), trying the next one");
                    notStarted.add(l.label() + ": " + (why.isEmpty() ? "exit code " + r.exitCode() : why));
                    launcher++;
                    continue;
                }
                if (!plugin) return r;
                if (MavenErrors.pluginUnavailable(r.output()) && version + 1 < versions.size()) {
                    Log.info("maven: maven-dependency-plugin " + pluginLabel() + " cannot be used, trying the next version");
                    networkDown |= MavenErrors.network(r.output());
                    version++;
                    continue;
                }
                // The project's own version ("") is always a good choice: in a closed network it is there every time.
                // Otherwise remember only a version that worked in a healthy run: one picked while the repository was down
                // (e.g. an old copy in the local repository) would otherwise stay first after the network is back.
                if ((!networkDown || v.isEmpty()) && (r.ok() || !MavenErrors.notStarted(r) && !MavenErrors.pluginUnavailable(r.output())
                        && !MavenErrors.network(r.output()))) {
                    rememberPluginVersion(dir, v);
                }
                return r;
            }
        }

        String launcherLabel() {
            return launchers.isEmpty() ? "no Maven" : launchers.get(launcher).label();
        }

        String pluginLabel() {
            String v = versions.get(version);
            return v.isEmpty() ? "(version chosen by the project/Maven)" : v;
        }

        /** Maven installations that could not start before the one used, for the error text. */
        String notStartedNote() {
            return notStarted.isEmpty() ? "" : "could not start " + String.join("; ", notStarted) + ". ";
        }
    }

    /**
     * Plugin versions to try: the configured one, the one that worked last time for this build, jnav's
     * default, the one the project or Maven chooses (in a closed network the corporate repository surely
     * has the version the project builds with), the newest 3.x already in the local repository.
     */
    static List<String> pluginVersions(MavenSetup setup, Path dir) {
        Set<String> out = new LinkedHashSet<>();
        if (setup.pluginVersion() != null) {
            out.add(setup.pluginVersion());
            return List.copyOf(out);
        }
        String last = rememberedPluginVersion(dir);
        if (last != null) out.add(last);
        out.add(DEFAULT_PLUGIN_VERSION);
        out.add(PROJECT_PLUGIN_VERSION);
        String local = newestLocalPlugin(setup.localRepo().path());
        if (local != null) out.add(local);
        return List.copyOf(out);
    }

    private static Path rememberFile(Path dir) {
        return ClasspathCache.dir().resolve("maven-plugin-" + Hashing.of(dir.toAbsolutePath().normalize().toString()) + ".txt");
    }

    private static String rememberedPluginVersion(Path dir) {
        try {
            Path f = rememberFile(dir);
            if (!Files.isRegularFile(f)) return null;
            String v = Files.readString(f, StandardCharsets.UTF_8).trim();
            return v.equals("project") ? PROJECT_PLUGIN_VERSION : v.isEmpty() ? null : v;
        } catch (IOException e) {
            return null;
        }
    }

    private static void rememberPluginVersion(Path dir, String v) {
        try {
            Path f = rememberFile(dir);
            Files.createDirectories(f.getParent());
            Files.writeString(f, v.isEmpty() ? "project" : v, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Log.warn("cannot remember the plugin version for " + dir, e);
        }
    }

    /** Newest maven-dependency-plugin 3.x+ whose jar is in the local repository, or null. */
    static String newestLocalPlugin(Path localRepo) {
        if (localRepo == null) return null;
        Path base = localRepo.resolve("org/apache/maven/plugins/maven-dependency-plugin");
        String best = null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(base, Files::isDirectory)) {
            for (Path d : ds) {
                String v = d.getFileName().toString();
                if (!Files.isRegularFile(d.resolve("maven-dependency-plugin-" + v + ".jar"))) continue;
                if (compareVersions(v, "3.0") < 0) continue;
                if (best == null || compareVersions(v, best) > 0) best = v;
            }
        } catch (IOException | RuntimeException ignored) {
            // no local copy
        }
        return best;
    }

    /** Numeric comparison of dotted versions; qualifiers after the numbers count as lower. */
    static int compareVersions(String a, String b) {
        String[] x = a.split("[.-]");
        String[] y = b.split("[.-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            Integer p = i < x.length ? num(x[i]) : Integer.valueOf(0);
            Integer q = i < y.length ? num(y[i]) : Integer.valueOf(0);
            if (p == null || q == null) {
                if (p == null && q == null) return 0;
                return p == null ? -1 : 1;
            }
            if (!p.equals(q)) return Integer.compare(p, q);
        }
        return 0;
    }

    private static Integer num(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---- module graph ------------------------------------------------------------------------------------

    /** A dependency node of {@code dependency:tree}. */
    record Node(String group, String artifact, String type, String classifier, String version) {
        String gav() {
            return group + ":" + artifact + ":" + version;
        }
    }

    /** Modules of the build ({@code g:a:v}) and every dependency node of their trees. */
    record Tree(Set<String> modules, List<Node> nodes) {
        /** Dependencies on modules of the same build. */
        Set<String> siblingDeps() {
            Set<String> out = new LinkedHashSet<>();
            for (Node n : nodes) if (modules.contains(n.gav())) out.add(n.gav());
            return out;
        }

        /** {@code g:a:} of sibling dependencies, as Maven prints them in errors. */
        Set<String> siblingGa() {
            Set<String> out = new LinkedHashSet<>();
            for (Node n : nodes) if (modules.contains(n.gav())) out.add(n.group + ":" + n.artifact + ":");
            return out;
        }
    }

    /** Parses the text output of {@code dependency:tree} (stable since plugin 3.0) for all modules. */
    static Tree parseTree(List<String> lines) {
        Set<String> modules = new LinkedHashSet<>();
        List<Node> nodes = new ArrayList<>();
        for (String raw : lines) {
            if (raw.isBlank()) continue;
            int i = 0;
            while (i < raw.length() && "|+-\\ ".indexOf(raw.charAt(i)) >= 0) i++;
            String coords = raw.substring(i).trim();
            int sp = coords.indexOf(' ');
            if (sp > 0) coords = coords.substring(0, sp); // " (optional)", " (version managed from ...)"
            String[] p = coords.split(":");
            if (i == 0) {
                if (p.length >= 4) modules.add(p[0] + ":" + p[1] + ":" + p[p.length - 1]);
                continue;
            }
            switch (p.length) {
                case 4 -> nodes.add(new Node(p[0], p[1], p[2], null, p[3]));
                case 5 -> nodes.add(new Node(p[0], p[1], p[2], null, p[3]));
                case 6 -> nodes.add(new Node(p[0], p[1], p[2], p[3], p[4]));
                default -> { }
            }
        }
        return new Tree(modules, nodes);
    }

    /** Writes an empty jar (or war, ...) for every dependency on a sibling module into a tail repository. */
    static void writeStandIns(Tree tree, Path repo) throws IOException {
        for (Node n : tree.nodes()) {
            if (!tree.modules().contains(n.gav()) || "pom".equals(n.type())) continue;
            String ext = switch (n.type()) {
                case "jar", "test-jar", "ejb", "ejb-client", "maven-plugin", "bundle", "java-source", "javadoc" -> "jar";
                default -> n.type();
            };
            String classifier = n.classifier() != null ? n.classifier() : switch (n.type()) {
                case "test-jar" -> "tests";
                case "ejb-client" -> "client";
                case "java-source" -> "sources";
                case "javadoc" -> "javadoc";
                default -> null;
            };
            Path d = repo.resolve(n.group().replace('.', '/')).resolve(n.artifact()).resolve(n.version());
            Files.createDirectories(d);
            Path f = d.resolve(n.artifact() + "-" + n.version() + (classifier == null ? "" : "-" + classifier) + "." + ext);
            if (!Files.isRegularFile(f)) Files.write(f, EMPTY_ZIP);
        }
    }

    /** The build has several modules and the error names one of them as a dependency ({@code :artifactId:}). */
    static boolean mentionsModule(String output, Path root) {
        Set<String> ids = MavenTarget.moduleArtifactIds(root);
        if (ids.size() < 2) return false;
        Set<String> patterns = new LinkedHashSet<>();
        for (String id : ids) patterns.add(":" + id + ":");
        return mentionsAny(output, patterns);
    }

    /** The output names one of the artifacts in an error, not counting "for/on project X:" prefixes. */
    static boolean mentionsAny(String output, Set<String> gaPrefixes) {
        if (gaPrefixes.isEmpty()) return false;
        String o = FOR_PROJECT.matcher(output).replaceAll("");
        for (String line : o.split("\\R")) {
            if (!line.contains("[ERROR]") && !line.contains("dependency:") && !line.contains("artifact")) continue;
            for (String ga : gaPrefixes) if (line.contains(ga)) return true;
        }
        return false;
    }

    // ---- list output -------------------------------------------------------------------------------------

    static void parse(List<String> lines, Resolution res) {
        boolean resolvedSection = true;
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("The following files have been resolved")) resolvedSection = true;
            else if (t.startsWith("The following files have NOT been resolved")) resolvedSection = false;
            else if (resolvedSection) parseLine(t, res);
        }
    }

    /**
     * Parses {@code group:artifact:type[:classifier]:version:scope:path} and, for the sources goal,
     * {@code group:artifact:type:classifier:version:path}; optional {@code (optional)} and
     * {@code -- module x} suffixes. The path may contain ':' on Windows.
     */
    static void parseLine(String raw, Resolution res) {
        String line = raw.trim();
        if (line.isEmpty() || line.startsWith("The following") || line.equals("none")) return;
        line = line.replaceAll("\\s+--\\s+module\\s.*$", "").replaceAll("\\s*\\(optional\\)\\s*$", "").trim();
        String[] t = line.split(":");
        if (t.length < 6) return;
        int scopeAt = SCOPES.contains(t[4]) ? 4 : (t.length > 6 && SCOPES.contains(t[5]) ? 5 : -1);
        String classifier;
        String version;
        int pathAt;
        if (scopeAt >= 0) {
            classifier = scopeAt == 5 ? t[3] : null;
            version = t[scopeAt - 1];
            pathAt = scopeAt + 1;
        } else {
            classifier = t[3];
            version = t[4];
            pathAt = 5;
        }
        String coords = t[0] + ":" + t[1] + ":" + version;
        String path = String.join(":", Arrays.copyOfRange(t, pathAt, t.length)).trim();
        if (path.isEmpty()) return;
        if (res.ignoreUnder != null) {
            try {
                if (Path.of(path).toAbsolutePath().normalize().startsWith(res.ignoreUnder.toAbsolutePath().normalize())) return;
            } catch (RuntimeException ignored) {
                // not a path: handled below
            }
        }
        if ("sources".equals(classifier)) res.sources(coords, path);
        else if (!"javadoc".equals(classifier)) {
            String scope = scopeAt >= 0 ? t[scopeAt] : "unknown scope";
            res.artifact(coords, path, scopeAt >= 0 ? scopeRank(scope) : Artifact.OTHER, scope);
        }
    }

    static int scopeRank(String scope) {
        return switch (scope) {
            case "compile", "provided", "system" -> Artifact.MAIN_COMPILE;
            case "runtime" -> Artifact.MAIN_RUNTIME;
            case "test" -> Artifact.TEST_COMPILE;
            default -> Artifact.OTHER;
        };
    }
}
