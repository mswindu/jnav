package dev.jnav.build;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Collects artifacts reported by a build tool, merging duplicates and keeping the best rank. */
final class Resolution {
    private final Map<String, Artifact> byJar = new LinkedHashMap<>();
    private final Map<String, String> sources = new LinkedHashMap<>();
    final List<String> failures = new ArrayList<>();
    /** Files below this directory are jnav's own stand-ins, not dependencies. */
    Path ignoreUnder;
    /** Directories of the build's projects as Gradle or Maven reports them. */
    final List<String> projectDirs = new ArrayList<>();
    /** Directories of the builds that a Gradle build includes. */
    final List<String> includedBuilds = new ArrayList<>();
    /** Lowest Java release the build's modules compile for, or null if unknown. */
    Integer javaRelease;

    void artifact(String coords, String jarPath, int rank, String scope) {
        if (!jarPath.toLowerCase().endsWith(".jar")) return;
        Path p = Path.of(jarPath);
        if (!Files.isRegularFile(p)) return;
        String key = p.toAbsolutePath().normalize().toString();
        add(new Artifact(coords, key, null, rank, scope));
    }

    /** A jar the build names by file. Kept also when it does not exist: a task of the build may create it later. */
    void file(String label, Path jar, int rank, String scope) {
        add(new Artifact(label, jar.toString(), null, rank, scope, true));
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

    void javaRelease(int r) {
        if (r > 0 && (javaRelease == null || r < javaRelease)) javaRelease = r;
    }

    /** See {@link ResolvedBuild#projects}. */
    List<String> projects(Path root) {
        return projectDirs.isEmpty() ? null : relative(projectDirs, root);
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
            out.add(s != null ? a.withSources(s) : a);
        }
        out.sort(Comparator.comparingInt(Artifact::rank));
        return out;
    }
}
