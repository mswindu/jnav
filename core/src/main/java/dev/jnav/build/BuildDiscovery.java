package dev.jnav.build;

import dev.jnav.util.NetworkPaths;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Finds Gradle/Maven builds for a start directory:
 * inside a build its outermost root; in a workspace folder (e.g. a spec project with
 * {@code repositories/}) every build below it.
 */
public final class BuildDiscovery {
    static final Set<String> SKIP_DIRS = Set.of(
            "node_modules", "build", "target", "out", "bin", "src", "dist", "venv", "__pycache__");
    private static final int MAX_DEPTH = 6;

    /** Folders of a home directory with thousands of directories and no projects of the user. */
    private static final Set<String> SKIP_IN_HOME = Set.of("AppData", "Library");

    private BuildDiscovery() {}

    public static List<BuildRoot> discover(Path start) {
        Path s = start.toAbsolutePath().normalize();
        if (hasBuildFiles(s)) return List.of(rootOf(s));

        List<BuildRoot> below = searchBelow(s, Set.of(), Integer.MAX_VALUE, Long.MAX_VALUE);
        if (!below.isEmpty()) return below;

        BuildRoot enclosing = enclosing(s);
        return enclosing == null ? List.of() : List.of(enclosing);
    }

    /** Root of the build that {@code dir} is in, or null. Looks at {@code dir} and above it only. */
    public static BuildRoot enclosing(Path dir) {
        for (Path d = dir.toAbsolutePath().normalize(); d != null; d = d.getParent()) {
            if (hasBuildFiles(d)) return rootOf(d);
        }
        return null;
    }

    /**
     * A few builds below a directory that may hold everything the user has, to name them as examples: stops after
     * {@code max} builds or {@code limit}.
     */
    public static List<BuildRoot> sample(Path start, int max, Duration limit) {
        return searchBelow(start.toAbsolutePath().normalize(), SKIP_IN_HOME, max, System.nanoTime() + limit.toNanos());
    }

    /** Walks up while parents are part of the same build (Gradle subprojects, Maven modules). */
    private static BuildRoot rootOf(Path dir) {
        Path top = dir;
        for (Path d = dir.getParent(); d != null && hasBuildFiles(d); d = d.getParent()) top = d;
        return new BuildRoot(top, kindOf(top));
    }

    private static List<BuildRoot> searchBelow(Path start, Set<String> skip, int max, long deadline) {
        List<BuildRoot> found = new ArrayList<>();
        Deque<Path> queue = new ArrayDeque<>();
        Deque<Integer> depth = new ArrayDeque<>();
        queue.add(start);
        depth.add(0);
        while (!queue.isEmpty() && found.size() < max && System.nanoTime() < deadline) {
            Path dir = queue.poll();
            int d = depth.poll();
            if (d > 0 && hasBuildFiles(dir)) {
                found.add(new BuildRoot(dir, kindOf(dir)));
                continue;
            }
            if (d >= MAX_DEPTH) continue;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, NetworkPaths::isDirectory)) {
                for (Path child : ds) {
                    String name = child.getFileName().toString();
                    if (name.startsWith(".") || SKIP_DIRS.contains(name) || skip.contains(name)) continue;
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
        return isGradle(d) || NetworkPaths.isFile(d.resolve("pom.xml"));
    }

    /** Certainly none: false also when the directory cannot be read. A link counts, wherever it leads. */
    public static boolean hasNoBuildFiles(Path d) {
        return Stream.of("settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts", "pom.xml")
                .allMatch(f -> Files.notExists(d.resolve(f), LinkOption.NOFOLLOW_LINKS));
    }

    static boolean isGradle(Path d) {
        return NetworkPaths.isFile(d.resolve("settings.gradle"))
                || NetworkPaths.isFile(d.resolve("settings.gradle.kts"))
                || NetworkPaths.isFile(d.resolve("build.gradle"))
                || NetworkPaths.isFile(d.resolve("build.gradle.kts"));
    }

    static BuildRoot.Kind kindOf(Path d) {
        return isGradle(d) ? BuildRoot.Kind.GRADLE : BuildRoot.Kind.MAVEN;
    }
}
