package dev.jnav.build;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * Finds Gradle/Maven builds for a start directory:
 * inside a build its outermost root; in a workspace folder (e.g. a spec project with
 * {@code repositories/}) every build below it.
 */
public final class BuildDiscovery {
    static final Set<String> SKIP_DIRS = Set.of(
            "node_modules", "build", "target", "out", "bin", "src", "dist", "venv", "__pycache__");
    private static final int MAX_DEPTH = 6;

    private BuildDiscovery() {}

    public static List<BuildRoot> discover(Path start) {
        Path s = start.toAbsolutePath().normalize();
        if (hasBuildFiles(s)) return List.of(rootOf(s));

        List<BuildRoot> below = searchBelow(s);
        if (!below.isEmpty()) return below;

        for (Path d = s.getParent(); d != null; d = d.getParent()) {
            if (hasBuildFiles(d)) return List.of(rootOf(d));
        }
        return List.of();
    }

    /** Walks up while parents are part of the same build (Gradle subprojects, Maven modules). */
    private static BuildRoot rootOf(Path dir) {
        Path top = dir;
        for (Path d = dir.getParent(); d != null && hasBuildFiles(d); d = d.getParent()) top = d;
        return new BuildRoot(top, kindOf(top));
    }

    private static List<BuildRoot> searchBelow(Path start) {
        List<BuildRoot> found = new ArrayList<>();
        Deque<Path> queue = new ArrayDeque<>();
        Deque<Integer> depth = new ArrayDeque<>();
        queue.add(start);
        depth.add(0);
        while (!queue.isEmpty()) {
            Path dir = queue.poll();
            int d = depth.poll();
            if (d > 0 && hasBuildFiles(dir)) {
                found.add(new BuildRoot(dir, kindOf(dir)));
                continue;
            }
            if (d >= MAX_DEPTH) continue;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, Files::isDirectory)) {
                for (Path child : ds) {
                    String name = child.getFileName().toString();
                    if (name.startsWith(".") || SKIP_DIRS.contains(name)) continue;
                    queue.add(child);
                    depth.add(d + 1);
                }
            } catch (IOException | RuntimeException ignored) {
                // unreadable directory: skip
            }
        }
        found.sort(Comparator.comparing(b -> b.dir().toString()));
        return found;
    }

    static boolean hasBuildFiles(Path d) {
        return isGradle(d) || Files.isRegularFile(d.resolve("pom.xml"));
    }

    static boolean isGradle(Path d) {
        return Files.isRegularFile(d.resolve("settings.gradle"))
                || Files.isRegularFile(d.resolve("settings.gradle.kts"))
                || Files.isRegularFile(d.resolve("build.gradle"))
                || Files.isRegularFile(d.resolve("build.gradle.kts"));
    }

    static BuildRoot.Kind kindOf(Path d) {
        return isGradle(d) ? BuildRoot.Kind.GRADLE : BuildRoot.Kind.MAVEN;
    }
}
