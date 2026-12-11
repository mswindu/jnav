package dev.jnav.build;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Collects artifacts reported by a build tool, merging duplicates and keeping the best rank. */
final class Resolution {
    private final Map<String, Artifact> byJar = new LinkedHashMap<>();
    private final Map<String, String> sources = new LinkedHashMap<>();
    final List<String> failures = new ArrayList<>();
    /** Files below this directory are jnav's own stand-ins, not dependencies. */
    Path ignoreUnder;
    /** Directories of the build's projects as Gradle reports them. */
    final List<String> projectDirs = new ArrayList<>();
    /** Lowest Java release the build's modules compile for, or null if unknown. */
    Integer javaRelease;

    void artifact(String coords, String jarPath, int rank, String scope) {
        if (!jarPath.toLowerCase().endsWith(".jar")) return;
        Path p = Path.of(jarPath);
        if (!Files.isRegularFile(p)) return;
        String key = p.toAbsolutePath().normalize().toString();
        Artifact prev = byJar.get(key);
        if (prev == null || rank < prev.rank()) byJar.put(key, new Artifact(coords, key, null, rank, scope));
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
