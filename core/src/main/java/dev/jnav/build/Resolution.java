package dev.jnav.build;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Collects artifacts reported by a build tool, merging duplicates and keeping the best rank. */
final class Resolution {
    private final Map<String, Artifact> byJar = new LinkedHashMap<>();
    private final Map<String, String> sources = new LinkedHashMap<>();
    final List<String> failures = new ArrayList<>();
    /** Files below this directory are jnav's own stand-ins, not dependencies. */
    Path ignoreUnder;
    /** The word in the name of a configuration, not a part of one as in {@code latestDebugCompileClasspath}. */
    private static final Pattern TEST = Pattern.compile("(?:^t|T)ests?(?![a-z])");
    /** Those the build tool reported, in its order. */
    final List<Module> modules = new ArrayList<>();
    /** Directories of the builds that a Gradle build includes. */
    final List<String> includedBuilds = new ArrayList<>();

    static final class Module {
        final String dir;
        /** Of a Maven module; null if it was not reported. */
        Path pom;
        /** Null if unknown. */
        Integer javaRelease;
        /** See {@link ResolvedBuild.Module#empty}. */
        boolean empty;
        /** By library ({@code group:artifact}). */
        private final Map<String, Seen> seen = new HashMap<>();
        /** Jars on its classpaths that it names by file. */
        private final Set<String> files = new HashSet<>();

        private Module(String dir) {
            this.dir = dir;
        }
    }

    /** The versions of a library on the best classpath of a module; the smaller {@code order} is the better one. */
    private record Seen(int order, Set<String> coords) {}

    /** The artifacts that follow belong to this module. */
    Module module(String dir) {
        Module m = new Module(dir);
        modules.add(m);
        return m;
    }

    void artifact(String coords, String jarPath, int rank, String scope) {
        if (!jarPath.toLowerCase().endsWith(".jar")) return;
        Path p = Path.of(jarPath);
        if (!Files.isRegularFile(p)) return;
        String key = p.toAbsolutePath().normalize().toString();
        add(new Artifact(coords, key, null, rank, scope));
        if (!modules.isEmpty() && rank < Artifact.OTHER) see(modules.get(modules.size() - 1), coords, rank, scope);
    }

    private static void see(Module module, String coords, int rank, String scope) {
        // Android has classpaths for each variant and for the tests of each: debugAndroidTestCompileClasspath
        int order = 2 * rank + (TEST.matcher(scope).find() ? 1 : 0);
        Seen best = module.seen.get(Artifact.library(coords));
        if (best == null || order < best.order()) {
            best = new Seen(order, new HashSet<>());
            module.seen.put(Artifact.library(coords), best);
        }
        if (order == best.order()) best.coords().add(coords);
    }

    /** A jar the build names by file. Kept also when it does not exist: a task of the build may create it later. */
    void file(String label, Path jar, int rank, String scope) {
        add(new Artifact(label, jar.toString(), null, rank, scope, true));
        if (!modules.isEmpty() && rank < Artifact.OTHER) modules.get(modules.size() - 1).files.add(jar.toString());
    }

    private void add(Artifact a) {
        Artifact prev = byJar.get(a.jar());
        if (prev == null) {
            byJar.put(a.jar(), a);
            return;
        }
        Artifact nearest = a.rank() < prev.rank() ? a : prev;
        // files(configurations.x) names a jar of a repository by file: its coordinates say more than its path
        Artifact named = prev.file() && !a.file() ? a : !prev.file() && a.file() ? prev : nearest;
        byJar.put(a.jar(), new Artifact(named.coords(), a.jar(), null, nearest.rank(), nearest.scope(), named.file()));
    }

    void sources(String coords, String path) {
        if (Files.isRegularFile(Path.of(path))) sources.put(coords, Path.of(path).toAbsolutePath().normalize().toString());
    }

    void failure(String f) {
        if (failures.size() < 200 && !failures.contains(f)) failures.add(f);
    }

    /** Folders of the modules relative to the root, or null if the build tool did not report them. */
    List<String> folders(Path root) {
        return modules.isEmpty() ? null : relative(modules.stream().map(m -> m.dir).toList(), root);
    }

    /** See {@link ResolvedBuild#modules}. */
    List<ResolvedBuild.Module> modules(Path root) {
        List<String> folders = folders(root);
        if (folders == null) return null;
        List<ResolvedBuild.Module> out = new ArrayList<>();
        for (int i = 0; i < folders.size(); i++) {
            out.add(new ResolvedBuild.Module(folders.get(i), modules.get(i).javaRelease, modules.get(i).empty));
        }
        return out;
    }

    /** See {@link ResolvedBuild#includedBuilds}. */
    List<String> includedBuilds(Path root) {
        return relative(includedBuilds, root);
    }

    private static List<String> relative(List<String> dirs, Path root) {
        Path given = root.toAbsolutePath().normalize();
        Path real = realPath(root); // build tools may report either
        List<String> out = new ArrayList<>();
        for (String dir : dirs) {
            Path d = Path.of(dir).toAbsolutePath().normalize();
            // on another drive of Windows there is no relative path
            Path path = Stream.of(given, real).filter(from -> from.getRoot().equals(d.getRoot())).map(from -> from.relativize(d))
                    .min(Comparator.comparingInt(Path::getNameCount)).orElse(d);
            out.add(path.toString().replace('\\', '/'));
        }
        return out;
    }

    /** With links resolved; the given path if it cannot be read. */
    static Path realPath(Path root) {
        try {
            return root.toRealPath();
        } catch (IOException e) {
            return root.toAbsolutePath().normalize();
        }
    }

    List<Artifact> artifacts() {
        List<Artifact> out = new ArrayList<>();
        for (Artifact a : byJar.values()) {
            String s = sources.get(a.coords());
            Artifact full = s != null ? a.withFiles(a.jar(), s) : a;
            out.add(modules.isEmpty() ? full : full.withModules(modulesThatSee(a)));
        }
        out.sort(Comparator.comparingInt(Artifact::rank));
        return out;
    }

    private List<Integer> modulesThatSee(Artifact a) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < modules.size(); i++) {
            Seen best = modules.get(i).seen.get(Artifact.library(a.coords()));
            if (best != null && best.coords().contains(a.coords()) || modules.get(i).files.contains(a.jar())) out.add(i);
        }
        return out;
    }
}
