package dev.jnav.build;

import dev.jnav.util.Log;
import dev.jnav.util.Proc;
import dev.jnav.util.Text;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Runs maven-dependency-plugin (list + sources) and parses the resolved file list. */
public final class MavenResolver {
    static final String PLUGIN = "org.apache.maven.plugins:maven-dependency-plugin:3.8.1";
    private static final Duration TIMEOUT = Duration.ofMinutes(20);
    private static final Set<String> SCOPES = Set.of("compile", "provided", "runtime", "test", "system", "import");
    private static final Pattern FAILED_PROJECT = Pattern.compile("Failed to execute goal(?: .*?)? on project ([^:\\s]+): (.*)");

    private MavenResolver() {}

    public static ResolvedBuild resolve(BuildRoot root, String key, Path workDir) throws IOException {
        Files.createDirectories(workDir);
        List<String> notes = new ArrayList<>();
        Attempt a = attempt(root, workDir, false);
        if (a.failures.stream().anyMatch(f -> f.contains("Could not resolve dependencies"))) {
            // Modules that depend on sibling modules of the same build cannot be resolved before the
            // siblings are built. With the compile phase in the same run, Maven takes them from target/classes.
            Log.info("maven: dependencies between modules, retrying with the compile phase in " + root.dir());
            Attempt b = attempt(root, workDir, true);
            if (b.res.artifacts().size() >= a.res.artifacts().size()) {
                a = b;
                notes.add("modules were compiled (mvn compile) to resolve dependencies between them; target/ was updated");
            }
        }
        Resolution res = a.res;
        for (String f : a.failures) res.failure(f);
        String error = null;
        List<Artifact> artifacts = res.artifacts();
        if (!a.result.ok() && artifacts.isEmpty()) {
            List<String> errors = a.result.output().lines().filter(l -> l.contains("[ERROR]")).limit(3).toList();
            error = errors.isEmpty() ? "exit code " + a.result.exitCode() : Text.oneLine(String.join(" | ", errors), 400);
        }
        Integer release = null;
        try {
            release = MavenTarget.of(root.dir());
        } catch (RuntimeException e) {
            Log.warn("cannot read the Java release of " + root.dir(), e);
        }
        return new ResolvedBuild(root.dir().toString(), key, System.currentTimeMillis(), artifacts, res.failures, error, notes, release);
    }

    private record Attempt(Proc.Result result, Resolution res, List<String> failures) {}

    private static Attempt attempt(BuildRoot root, Path workDir, boolean compile) throws IOException {
        Path outFile = workDir.resolve("deps.txt");
        Files.deleteIfExists(outFile);
        List<String> cmd = Proc.toolCommand(root.dir(), "mvnw", "mvnw.cmd", "mvn");
        cmd.addAll(List.of("-B", "-q", "-fae"));
        if (compile) cmd.addAll(List.of("-DskipTests", "compile"));
        cmd.addAll(List.of(
                PLUGIN + ":list", PLUGIN + ":sources",
                "-DoutputAbsoluteArtifactFilename=true",
                "-DoutputFile=" + outFile,
                "-DappendOutput=true",
                "-DfailOnMissingClassifierArtifact=false"));
        Proc.Result r = Proc.run(cmd, root.dir(), workDir.resolve(compile ? "maven-compile.log" : "maven.log"), TIMEOUT);

        Resolution res = new Resolution();
        if (Files.isRegularFile(outFile)) parse(Files.readAllLines(outFile, StandardCharsets.UTF_8), res);
        List<String> failures = new ArrayList<>();
        for (String line : Text.lines(r.output())) {
            Matcher m = FAILED_PROJECT.matcher(line);
            if (m.find()) failures.add("module " + m.group(1) + ": " + Text.oneLine(m.group(2), 300));
        }
        if (r.timedOut()) failures.add("Maven timed out after " + TIMEOUT.toMinutes() + " min");
        return new Attempt(r, res, failures);
    }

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
