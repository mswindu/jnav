package dev.jnav.ops;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.jnav.build.Artifact;
import dev.jnav.build.BuildDiscovery;
import dev.jnav.build.BuildInputs;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.ClasspathCache;
import dev.jnav.build.ResolvedBuild;
import dev.jnav.config.Trust;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.util.Log;
import dev.jnav.workspace.Workspace;
import dev.jnav.workspace.Workspaces;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * What {@code jnav init} (npm/bin/init.js) asks the core: which builds are in a directory, and resolving them with
 * progress. Answers are JSON objects, one per line, read only by the launcher of the same version.
 */
public final class InitOps {
    /** Classes most users know, to show that jnav finds the project's own version of a library. */
    private static final List<String> POPULAR = List.of(
            "com.fasterxml.jackson.databind.ObjectMapper",
            "org.springframework.context.ApplicationContext",
            "org.slf4j.Logger",
            "com.google.common.collect.ImmutableList",
            "org.apache.commons.lang3.StringUtils");
    private static final int SAMPLE_BUILDS = 10;
    private static final Duration SAMPLE_LIMIT = Duration.ofSeconds(3);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private enum Outcome { RESOLVING, READY, INCOMPLETE, FAILED, UNTRUSTED }

    private record Probe(String dir, boolean trusted, String tooBroad, List<Build> builds) {}

    /**
     * @param list        the cached dependency list, {@code ready}, {@code gaps} or null (none for the present build files)
     * @param missingJars jars of the list that the build names by file and that do not exist
     */
    private record Build(String root, String tool, boolean trusted, String tooBroad, String list, List<String> missingJars) {}

    private record BroadTrust(String path, String reason) {}

    /** {@code message}: what went wrong in this build; {@code advice}: what to do, often the same for many builds. */
    private record Progress(String dir, String build, String root, String tool, String status, int jars, long sources,
                            String message, String advice) {}

    /** The query that shows whether the agent can use jnav; {@code from}: the jar's coordinates, null for a JDK class. */
    record Check(String dir, String query, String from) {}

    private InitOps() {}

    /**
     * One line per directory: the builds in it, whether they are trusted and resolved; then one with the trusted
     * directories that are too broad. Changes nothing and runs no build tool.
     */
    public static String probe(List<Path> dirs) {
        StringBuilder sb = new StringBuilder();
        for (Path d : dirs) {
            Path dir = d.toAbsolutePath().normalize();
            String tooBroad = Trust.tooBroad(dir);
            List<BuildRoot> found = tooBroad == null ? BuildDiscovery.discover(dir)
                    : BuildDiscovery.sample(dir, SAMPLE_BUILDS, SAMPLE_LIMIT);
            List<Build> builds = new ArrayList<>();
            for (BuildRoot b : found) {
                ResolvedBuild list = ClasspathCache.load(BuildInputs.key(b), b);
                builds.add(new Build(b.dir().toString(), b.label(), Trust.isTrusted(b.dir()), Trust.tooBroad(b.dir()),
                        list == null ? null : list.partial() ? "gaps" : "ready", list == null ? List.of() : missingJars(list, b)));
            }
            sb.append(GSON.toJson(new Probe(dir.toString(), Trust.isTrusted(dir), tooBroad, builds))).append('\n');
        }
        List<BroadTrust> broad = new ArrayList<>();
        for (Path p : Trust.list()) {
            String reason = Trust.tooBroad(p);
            if (reason != null) broad.add(new BroadTrust(p.toString(), reason));
        }
        return sb.append(GSON.toJson(Map.of("broadTrust", broad))).append('\n').toString();
    }

    private static List<String> missingJars(ResolvedBuild list, BuildRoot b) {
        return list.absentJars(b.dir()).stream().filter(Artifact::onClasspath).map(Artifact::coords).toList();
    }

    /**
     * Trusts {@code trust}, then resolves the builds of each directory, one directory after another (Maven runs in
     * parallel would share one local repository), however long it takes. Gives {@code line} each step as it happens;
     * the last line is {@code {"done":true}}.
     */
    public static void warm(Workspaces workspaces, List<Path> dirs, List<Path> trust, Consumer<String> line) {
        for (Path p : trust) {
            try {
                line.accept(GSON.toJson(Map.of("trusted", Trust.add(p).toString())));
            } catch (IOException e) {
                Log.warn("cannot trust " + p, e);
                line.accept(GSON.toJson(Map.of("error", String.valueOf(e.getMessage()))));
            }
        }
        Check check = null;
        for (Path dir : dirs) {
            Workspace ws = workspaces.get(dir);
            ws.retryIncompleteLists();
            Map<Workspace.BuildState, Outcome> reported = new HashMap<>();
            ClassIndex ix = ws.awaitAll(() -> reportChanges(ws, reported, line));
            if (check == null || check.from() == null) check = check(ws.dir(), ws, ix);
        }
        if (check != null) line.accept(GSON.toJson(Map.of("check", check)));
        line.accept(GSON.toJson(Map.of("done", true)));
    }

    private static void reportChanges(Workspace ws, Map<Workspace.BuildState, Outcome> reported, Consumer<String> line) {
        for (Workspace.BuildState b : ws.builds()) {
            Outcome now;
            if (b.settled()) now = outcome(ws, b);
            else if (b.status == Workspace.Status.RESOLVING) now = Outcome.RESOLVING;
            else continue;
            if (reported.put(b, now) == now) continue;
            int jars = b.hasResult() ? b.result.artifacts().size() - ws.absentJars(b).size() : 0;
            long sources = b.hasResult() ? b.result.artifacts().stream().filter(a -> a.sources() != null).count() : 0;
            line.accept(GSON.toJson(new Progress(ws.dir().toString(), b.name, b.root.dir().toString(), b.root.label(),
                    now.name().toLowerCase(), jars, sources, message(ws, b, now), advice(b, now))));
        }
    }

    private static Outcome outcome(Workspace ws, Workspace.BuildState b) {
        if (b.status == Workspace.Status.UNTRUSTED) return Outcome.UNTRUSTED;
        if (!b.hasResult()) return Outcome.FAILED;
        // an older list is served: the build tool failed, or was not allowed to run
        if (b.stale) return Trust.isTrusted(b.root.dir()) ? Outcome.FAILED : Outcome.UNTRUSTED;
        if (b.result.partial() && b.result.artifacts().isEmpty()) return Outcome.FAILED;
        return b.result.partial() || !ws.missingJars(b).isEmpty() ? Outcome.INCOMPLETE : Outcome.READY;
    }

    private static String message(Workspace ws, Workspace.BuildState b, Outcome outcome) {
        if (outcome == Outcome.RESOLVING || outcome == Outcome.READY || outcome == Outcome.UNTRUSTED) return null;
        if (b.stale) return withoutAdvice(b) + " (the previous list is used meanwhile)";
        if (!b.hasResult()) return withoutAdvice(b);
        List<String> failures = b.result.failures();
        if (!b.result.partial()) return "jars named in the build files were not found, e.g. " + ws.missingJars(b).get(0);
        return failures.size() + " configuration(s) or module(s) not resolved, e.g. " + failures.get(0);
    }

    /** The build tool's own words say little next to the advice ("Plugin x or one of..."): {@code jnav status} has them. */
    private static String withoutAdvice(Workspace.BuildState b) {
        return b.advice == null ? b.message : b.root.label() + " failed";
    }

    private static String advice(Workspace.BuildState b, Outcome outcome) {
        if (outcome != Outcome.FAILED && outcome != Outcome.INCOMPLETE) return null;
        return b.stale || !b.hasResult() ? b.advice : b.result.hint();
    }

    static Check check(Path dir, Workspace ws, ClassIndex ix) {
        Resolver rs = new Resolver(ix, ws.modules()); // the lookup that is checked chooses the version of a library like this
        for (String name : POPULAR) {
            ClassRef ref = rs.ref(name);
            if (ref != null) return new Check(dir.toString(), name, ref.container().label());
        }
        for (Container c : ix.containers()) {
            if (c.isJdk()) continue;
            String name = firstPublicClass(c);
            // another jar may come first with the same class: the answer would name that one
            if (name != null && rs.ref(name).container() == c) return new Check(dir.toString(), name, c.label());
        }
        return new Check(dir.toString(), "java.util.List", null);
    }

    private static String firstPublicClass(Container c) {
        for (String internal : c.classNames()) {
            if (internal.contains("$")) continue;
            try {
                byte[] bytes = c.readClass(internal);
                if (bytes != null && (new ClassReader(bytes).getAccess() & Opcodes.ACC_PUBLIC) != 0) return internal.replace('/', '.');
            } catch (IOException | RuntimeException e) {
                return null; // an unreadable jar or a class file newer than ASM knows: the next jar will do
            }
        }
        return null;
    }
}
