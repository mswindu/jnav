package dev.jnav.ops;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.jnav.build.BuildDiscovery;
import dev.jnav.build.BuildRoot;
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

    private record Build(String root, String tool, boolean trusted, String tooBroad) {}

    private record Progress(String dir, String build, String root, String tool, String status, int jars, long sources, String message) {}

    /** The query that shows whether the agent can use jnav; {@code from}: the jar's coordinates, null for a JDK class. */
    private record Check(String dir, String query, String from) {}

    private InitOps() {}

    /** One line per directory: the builds in it and whether they are trusted. Changes nothing. */
    public static String probe(List<Path> dirs) {
        StringBuilder sb = new StringBuilder();
        for (Path d : dirs) {
            Path dir = d.toAbsolutePath().normalize();
            String tooBroad = Trust.tooBroad(dir);
            List<BuildRoot> found = tooBroad == null ? BuildDiscovery.discover(dir)
                    : BuildDiscovery.sample(dir, SAMPLE_BUILDS, SAMPLE_LIMIT);
            List<Build> builds = new ArrayList<>();
            for (BuildRoot b : found) {
                builds.add(new Build(b.dir().toString(), b.label(), Trust.isTrusted(b.dir()), Trust.tooBroad(b.dir())));
            }
            sb.append(GSON.toJson(new Probe(dir.toString(), Trust.isTrusted(dir), tooBroad, builds))).append('\n');
        }
        return sb.toString();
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
            if (check == null || check.from() == null) check = check(ws.dir(), ix);
        }
        if (check != null) line.accept(GSON.toJson(Map.of("check", check)));
        line.accept(GSON.toJson(Map.of("done", true)));
    }

    private static void reportChanges(Workspace ws, Map<Workspace.BuildState, Outcome> reported, Consumer<String> line) {
        for (Workspace.BuildState b : ws.builds()) {
            Outcome now;
            if (b.settled()) now = outcome(b);
            else if (b.status == Workspace.Status.RESOLVING) now = Outcome.RESOLVING;
            else continue;
            if (reported.put(b, now) == now) continue;
            int jars = b.hasResult() ? b.result.artifacts().size() : 0;
            long sources = b.hasResult() ? b.result.artifacts().stream().filter(a -> a.sources() != null).count() : 0;
            line.accept(GSON.toJson(new Progress(ws.dir().toString(), b.name, b.root.dir().toString(), b.root.label(),
                    now.name().toLowerCase(), jars, sources, message(b, now))));
        }
    }

    private static Outcome outcome(Workspace.BuildState b) {
        if (b.status == Workspace.Status.UNTRUSTED) return Outcome.UNTRUSTED;
        if (!b.hasResult()) return Outcome.FAILED;
        // an older list is served: the build tool failed, or was not allowed to run
        if (b.stale) return Trust.isTrusted(b.root.dir()) ? Outcome.FAILED : Outcome.UNTRUSTED;
        if (!b.result.partial()) return Outcome.READY;
        return b.result.artifacts().isEmpty() ? Outcome.FAILED : Outcome.INCOMPLETE;
    }

    private static String message(Workspace.BuildState b, Outcome outcome) {
        if (outcome == Outcome.RESOLVING || outcome == Outcome.READY || outcome == Outcome.UNTRUSTED) return null;
        if (b.stale) return b.message + " (the previous list is used meanwhile)";
        if (!b.hasResult()) return b.message;
        List<String> failures = b.result.failures();
        return failures.size() + " configuration(s) or module(s) not resolved, e.g. " + failures.get(0)
                + (b.result.hint() == null ? "" : ". " + b.result.hint());
    }

    private static Check check(Path dir, ClassIndex ix) {
        for (String name : POPULAR) {
            ClassRef ref = ix.primary(name);
            if (ref != null) return new Check(dir.toString(), name, ref.container().label());
        }
        for (Container c : ix.containers()) {
            if (c.isJdk()) continue;
            String name = firstPublicClass(c);
            // another jar may come first with the same class: the answer would name that one
            if (name != null && ix.primary(name).container() == c) return new Check(dir.toString(), name, c.label());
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
