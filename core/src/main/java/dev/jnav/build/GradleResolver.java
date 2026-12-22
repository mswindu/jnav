package dev.jnav.build;

import dev.jnav.util.Log;
import dev.jnav.util.Proc;
import dev.jnav.util.Text;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/** Runs Gradle with an init script from the cache and reads the jar list it writes. */
public final class GradleResolver {
    private static final Duration TIMEOUT = Duration.ofMinutes(20);

    private GradleResolver() {}

    private record Attempt(Proc.Result result, Resolution res, int files) {}

    public static ResolvedBuild resolve(BuildRoot root, String key, Path workDir) throws IOException {
        Files.createDirectories(workDir);
        Path init = workDir.resolve("jnav-init.gradle");
        try (InputStream in = GradleResolver.class.getResourceAsStream("/jnav/gradle-init.gradle")) {
            if (in == null) throw new IOException("init script resource missing");
            Files.write(init, in.readAllBytes());
        }
        List<String> notes = new ArrayList<>();
        Attempt a = attempt(root, init, workDir, null);
        if (missesToolchain(a.res)) {
            // The project's toolchain JDK is not installed; Gradle cannot compute the target JVM.
            int jvm = Runtime.version().feature();
            Log.info("gradle: toolchain JDK missing, resolving for Java " + jvm + " in " + root.dir());
            Attempt b = attempt(root, init, workDir, jvm);
            // with no toolchain failure left, b's failures (no network, say) are the ones to report, even with no more jars
            if (b.res.artifacts().size() > a.res.artifacts().size() || b.files > 0 && !missesToolchain(b.res)) {
                a = b;
                notes.add("the project's toolchain JDK is not installed; dependencies were resolved using the toolchain's "
                        + "Java version without that JDK");
            }
        }
        Resolution res = a.res;
        if (a.result.timedOut()) res.failure("Gradle timed out after " + TIMEOUT.toMinutes() + " min");
        String error = null;
        if (!a.result.ok()) {
            String reason = gradleError(a.result);
            if (a.files == 0) error = reason;
            else res.failure("Gradle finished with errors: " + reason);
        }
        String hint = null;
        if (error != null || !res.failures.isEmpty()) {
            hint = GradleErrors.hint(a.result.output() + "\n" + String.join("\n", res.failures), root.dir());
        }
        List<ResolvedBuild.Module> modules = res.modules(root.dir());
        return new ResolvedBuild(root.dir().toString(), key, System.currentTimeMillis(), res.artifacts(), res.failures, error, notes,
                ResolvedBuild.lowestRelease(modules), hint, null, leavesRoot(res, root.dir()), modules, res.includedBuilds(root.dir()));
    }

    private static boolean missesToolchain(Resolution res) {
        return res.failures.stream().anyMatch(GradleErrors::toolchainMissing);
    }

    private static Attempt attempt(BuildRoot root, Path init, Path workDir, Integer jvm) throws IOException {
        Path outDir = workDir.resolve("out");
        deleteTree(outDir);
        Files.createDirectories(outDir);
        Proc.Result r = run(root, init, outDir, workDir, true, jvm);
        if (!r.ok() && r.output().contains("Unknown command-line option '--no-configuration-cache'")) {
            r = run(root, init, outDir, workDir, false, jvm); // Gradle older than 6.6
        }
        Resolution res = new Resolution();
        int files = parseOutput(outDir, res, root.dir());
        return new Attempt(r, res, files);
    }

    private static Proc.Result run(BuildRoot root, Path init, Path outDir, Path workDir, boolean ccFlag, Integer jvm) throws IOException {
        List<String> cmd = Proc.toolCommand(root.dir(), BuildRoot.wrapper(root.dir(), "gradlew", "gradlew.bat"), "gradle");
        cmd.add("-q");
        cmd.add("--console=plain");
        cmd.add("--continue");
        cmd.add("--no-scan"); // Develocity may be set up to send a report of every build; every Gradle the init script needs has it
        if (ccFlag) cmd.add("--no-configuration-cache");
        // A project with Isolated Projects on refuses that option. The second is the name in older versions.
        cmd.add("-Dorg.gradle.isolated-projects=false");
        cmd.add("-Dorg.gradle.unsafe.isolated-projects=false");
        cmd.add("-I");
        cmd.add(init.toString());
        cmd.add("-PjnavOut=" + outDir);
        if (jvm != null) cmd.add("-PjnavJvm=" + jvm);
        cmd.add("jnavDeps");
        return Proc.run(cmd, root.dir(), workDir.resolve("gradle.log"), TIMEOUT);
    }

    static int parseOutput(Path outDir, Resolution res, Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(outDir, "*.tsv")) {
            ds.forEach(files::add);
        }
        List<List<String>> projects = new ArrayList<>();
        for (Path f : files) projects.add(Files.readAllLines(f, StandardCharsets.UTF_8));
        // The first jar with a class wins, so the order must be the same in every run. The first line names the project.
        projects.sort(Comparator.comparing(lines -> lines.isEmpty() ? "" : lines.get(0)));
        Set<Path> ownJars = ownJars(projects);
        List<Path> roots = List.of(root.toAbsolutePath().normalize(), Resolution.realPath(root)); // Gradle may report either
        for (List<String> lines : projects) {
            String project = "?";
            Resolution.Module module = null;
            int rank = 9;
            String conf = "?";
            for (String line : lines) {
                String[] t = line.split("\t");
                switch (t[0]) {
                    case "PROJECT" -> {
                        project = t.length > 1 ? t[1] : "?";
                        if (t.length > 2) module = res.module(t[2]);
                    }
                    case "INCLUDED" -> {
                        if (t.length > 1) res.includedBuilds.add(t[1]);
                    }
                    case "CONF" -> {
                        conf = t.length > 1 ? t[1] : "?";
                        rank = configurationRank(conf);
                    }
                    case "RELEASE" -> {
                        if (module != null && t.length > 1 && parseRelease(t[1]) > 0) module.javaRelease = parseRelease(t[1]);
                    }
                    case "EMPTY" -> {
                        if (module != null) module.empty = true;
                    }
                    case "ART" -> {
                        if (t.length >= 3) res.artifact(t[1], t[2], rank, conf);
                    }
                    case "FILE" -> {
                        if (t.length < 2) continue;
                        Path file = Path.of(t[1]).toAbsolutePath().normalize();
                        if (isLibrary(file) && !ownJars.contains(file)) res.file(label(file, roots), file, rank, conf);
                    }
                    case "SRC" -> {
                        if (t.length >= 3) res.sources(t[1], t[2]);
                    }
                    case "FAIL" -> res.failure("project " + project + ", configuration " + (t.length > 1 ? t[1] : "?")
                            + ": " + (t.length > 2 ? Text.oneLine(Text.withoutCredentials(t[2]), 400) : ""));
                    default -> { }
                }
            }
        }
        return files.size();
    }

    /** The jars of the build's own projects. One project may name the jar of another, but their classes are project code. */
    private static Set<Path> ownJars(List<List<String>> projects) {
        Set<Path> own = new HashSet<>();
        for (List<String> lines : projects) {
            for (String line : lines) {
                if (line.startsWith("OWN\t")) own.add(Path.of(line.substring(4)).toAbsolutePath().normalize());
            }
        }
        return own;
    }

    /** Not a directory of classes (the output of a source set), nor what {@code fileTree("libs")} takes along. */
    private static boolean isLibrary(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".jar") && !name.endsWith("-sources.jar") && !name.endsWith("-javadoc.jar");
    }

    /** {@code app/libs/x.jar} for a jar in the build: modules may have jars of the same name. Else the file's name. */
    private static String label(Path jar, List<Path> roots) {
        for (Path r : roots) {
            if (jar.startsWith(r)) return r.relativize(jar).toString().replace('\\', '/');
        }
        return jar.getFileName().toString();
    }

    /**
     * Whether a project of the build lies outside its root ({@code project(':x').projectDir = file('../x')}): its build
     * files are not in the cache key, so the list must not be shared with copies of the build. The key already ties
     * itself to such paths when it sees them in the build files; this catches what that text scan misses.
     */
    static boolean leavesRoot(Resolution res, Path root) {
        Path given = root.toAbsolutePath().normalize();
        Path real = Resolution.realPath(root);
        for (Resolution.Module m : res.modules) {
            try {
                Path p = Path.of(m.dir).toAbsolutePath().normalize();
                if (!p.startsWith(given) && !p.startsWith(real)) return true;
            } catch (InvalidPathException e) {
                return true;
            }
        }
        return false;
    }

    static int configurationRank(String conf) {
        return switch (conf) {
            case "compileClasspath" -> Artifact.MAIN_COMPILE;
            case "runtimeClasspath" -> Artifact.MAIN_RUNTIME;
            case "testCompileClasspath" -> Artifact.TEST_COMPILE;
            case "testRuntimeClasspath" -> Artifact.TEST_RUNTIME;
            default -> conf.endsWith("CompileClasspath") ? Artifact.OTHER_COMPILE
                    : conf.endsWith("RuntimeClasspath") ? Artifact.OTHER_RUNTIME : Artifact.OTHER;
        };
    }

    /** {@code 17}, {@code 1.8} -> 8; 0 if not a version. */
    static int parseRelease(String s) {
        String t = s.trim();
        if (t.startsWith("1.")) t = t.substring(2);
        try {
            return Integer.parseInt(t);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String gradleError(Proc.Result r) {
        if (r.timedOut()) return "timed out";
        String out = r.output();
        int i = out.indexOf("What went wrong:");
        if (i >= 0) {
            String rest = out.substring(i + "What went wrong:".length());
            int end = rest.indexOf("* Try:");
            return Text.oneLine(end > 0 ? rest.substring(0, end) : rest, 400);
        }
        // the wrapper failed before Gradle started: the exception, not the last lines of its stack trace
        int e = out.indexOf("Exception in thread");
        if (e >= 0) return Text.oneLine(out.substring(e).lines().findFirst().orElse(""), 400);
        List<String> tail = r.tail(5);
        return tail.isEmpty() ? "exit code " + r.exitCode() : Text.oneLine(String.join(" | ", tail), 400);
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
