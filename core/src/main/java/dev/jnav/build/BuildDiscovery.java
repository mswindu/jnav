package dev.jnav.build;

import dev.jnav.util.NetworkPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds Gradle/Maven builds for a start directory:
 * inside a build the root of that build, which may lie inside another one; in a workspace folder (e.g. a spec project with
 * {@code repositories/}) every build below it.
 */
public final class BuildDiscovery {
    static final Set<String> SKIP_DIRS = Set.of(
            "node_modules", "build", "target", "out", "bin", "src", "dist", "venv", "__pycache__");
    private static final int MAX_DEPTH = 6;
    public static final Set<String> BUILD_FILES =
            Set.of("settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts", "pom.xml");

    /** Folders of a home directory with thousands of directories and no projects of the user. */
    private static final Set<String> SKIP_IN_HOME = Set.of("AppData", "Library");
    private static final Pattern MODULE = Pattern.compile("<(module|subproject)>([^<]+)</\\1>");
    private static final Pattern POM_COMMENTS = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    /** Mostly off in jnav's run. */
    private static final Pattern POM_COMMENTS_AND_PROFILES = Pattern.compile("<!--.*?-->|<profiles>.*?</profiles>", Pattern.DOTALL);
    /** Comments (not {@code https://} and not the pattern {@code **}{@code /*}), and builds that are included, not modules. */
    private static final Pattern NOT_IN_SETTINGS = Pattern.compile("(?<!:)//[^\\r\\n]*|(?<!\\*)/\\*(?s:.*?)\\*/"
            + "|\\bincludeBuild\\s*\\(?\\s*(?:\"[^\"]*\"|'[^']*')");

    /** Modules that the POMs of a build name, by its root: one search asks again and again about the same few builds above. */
    private final Map<Path, Set<Path>> named = new HashMap<>();
    private final Map<Path, Optional<ResolvedBuild>> lastLists = new HashMap<>();

    private BuildDiscovery() {}

    public static List<BuildRoot> discover(Path start) {
        Path s = start.toAbsolutePath().normalize();
        BuildDiscovery search = new BuildDiscovery();
        if (hasBuildFiles(s)) return List.of(search.rootOf(s));
        Path build = search.buildOfModuleWithoutBuildFile(s);
        if (build != null) return List.of(search.rootOf(build));

        List<BuildRoot> below = searchBelow(s, Set.of(), Integer.MAX_VALUE, Long.MAX_VALUE);
        // below a folder of modules, as "core" with core/network, these are parts of the build around it
        if (!below.isEmpty()) return below.stream().map(b -> search.rootOf(b.dir())).distinct().toList();

        BuildRoot enclosing = enclosing(s);
        return enclosing == null ? List.of() : List.of(enclosing);
    }

    /** Root of the build that {@code dir} is in, or null. Looks at {@code dir} and above it only. */
    public static BuildRoot enclosing(Path dir) {
        for (Path d = dir.toAbsolutePath().normalize(); d != null; d = d.getParent()) {
            if (hasBuildFiles(d)) return new BuildDiscovery().rootOf(d);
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

    /**
     * The build that has this directory as a module, else a build of its own: an included build, a sample or a tool inside the
     * project. Its dependencies are not in the list of the build above, and "not found" there would be wrong. The build files
     * give a first guess, which misses modules added by code and takes some builds for modules; the list of the last run
     * decides, except that an outdated one may lack a new module.
     */
    private BuildRoot rootOf(Path dir) {
        List<Path> parts = new ArrayList<>(); // each may be a module of the next one
        for (Path d = dir; d != null; d = buildAbove(d)) parts.add(d);
        Path root = null;
        for (int i = parts.size() - 1; i > 0 && root == null; i--) if (!lacks(parts.get(i), dir)) root = parts.get(i);
        for (Path d = dir.getParent(); d != null && root == null; d = d.getParent()) if (hasInLastList(d, dir)) root = d;
        // where the build tool cannot be started, the build above is the only one that can answer
        if (root == null) root = parts.size() > 1 && !runsAlone(dir) ? parts.get(1) : dir;
        return new BuildRoot(root, kindOf(root));
    }

    /** The nearest directory whose build files may make this one a module, or null. */
    private Path buildAbove(Path module) {
        if (module.endsWith("buildSrc")) return null;
        boolean maven = NetworkPaths.isFile(module.resolve("pom.xml"));
        boolean mayBeUnnamed = isGradle(module) && !hasSettings(module); // code may include a module that lies next to the build above
        boolean settingsFound = false;
        for (Path d = module.getParent(); d != null; d = d.getParent()) {
            if (maven && !isGradle(d) && named.computeIfAbsent(d, root -> modules(root, POM_COMMENTS)).contains(module)) return d;
            mayBeUnnamed = mayBeUnnamed && hasBuildFiles(d);
            if (!settingsFound && hasSettings(d)) {
                if (mayBeUnnamed || settingsName(d, module)) return d;
                settingsFound = true; // like Gradle, looks no further than the nearest settings file
            }
        }
        return null;
    }

    /**
     * The build that has this directory as a module with code, or null. The script at the top may configure all modules, and the
     * builds inside such a module are its samples. A mere folder of modules is none, though Gradle calls it a project.
     */
    private Path buildOfModuleWithoutBuildFile(Path dir) {
        for (Path d = dir.getParent(); d != null; d = d.getParent()) {
            if (!hasSettings(d)) continue;
            ResolvedBuild last = lastList(d);
            String folder = relative(d, dir);
            if (last != null && last.modules() != null && last.modules().stream().anyMatch(m -> m.folder().equals(folder) && !m.empty())) return d;
            return NetworkPaths.isDirectory(dir.resolve("src")) && settingsName(d, dir) && !lacks(d, dir) ? d : null;
        }
        return null;
    }

    private boolean hasInLastList(Path build, Path dir) {
        ResolvedBuild last = lastList(build);
        return last != null && last.modules() != null && last.folders().contains(relative(build, dir));
    }

    /** The list of the build is up to date and has no such module. */
    private boolean lacks(Path build, Path dir) {
        ResolvedBuild last = lastList(build);
        return last != null && last.modules() != null && !hasInLastList(build, dir)
                && last.key().equals(BuildInputs.key(new BuildRoot(build, kindOf(build))));
    }

    private ResolvedBuild lastList(Path build) {
        return lastLists.computeIfAbsent(build, dir -> Optional.ofNullable(ClasspathCache.last(dir))).orElse(null);
    }

    private static String relative(Path root, Path dir) {
        return root.relativize(dir).toString().replace('\\', '/');
    }

    /** Whether the build tool can be started in a directory with build files that no build above has as a module. */
    public static boolean runsAlone(Path dir) {
        if (!isGradle(dir) || hasSettings(dir) || dir.endsWith("buildSrc")) return true;
        for (Path d = dir.getParent(); d != null; d = d.getParent()) if (hasSettings(d)) return false; // "not part of the build defined by"
        return true;
    }

    /** Folders of the modules that the POMs of a build name, relative to its root: for a run that did not report them. */
    static List<String> modules(Path root) {
        return modules(root, POM_COMMENTS_AND_PROFILES).stream().map(m -> relative(root, m)).toList();
    }

    private static Set<Path> modules(Path root, Pattern ignored) {
        Set<Path> found = new LinkedHashSet<>(List.of(root));
        Deque<Path> next = new ArrayDeque<>(found);
        while (!next.isEmpty()) {
            for (Path module : modulesOf(next.poll(), ignored)) if (found.add(module)) next.add(module);
        }
        return found;
    }

    /** {@code include(":core:network")}, {@code include 'core/network'}, {@code file("$rootDir/core/network")}. */
    private static boolean settingsName(Path dir, Path module) {
        List<String> names = new ArrayList<>();
        for (Path name : dir.relativize(module)) names.add(Pattern.quote(name.toString()));
        Pattern named = Pattern.compile("[\"'](?:\\$\\{?[\\w.]+}?/|[:./]*)" + String.join("[:/]", names) + "/?[\"']");
        String settings = text(dir.resolve("settings.gradle")) + "\n" + text(dir.resolve("settings.gradle.kts"));
        return named.matcher(NOT_IN_SETTINGS.matcher(settings).replaceAll("")).find();
    }

    /** Folders of the modules that the POM in this directory names, without what matches {@code ignored}. */
    private static List<Path> modulesOf(Path dir, Pattern ignored) {
        List<Path> out = new ArrayList<>();
        String pom = text(dir.resolve("pom.xml"));
        Matcher m = MODULE.matcher(ignored.matcher(pom).replaceAll(""));
        while (m.find()) {
            try {
                Path module = dir.resolve(m.group(2).trim().replace('\\', '/')).normalize();
                if (!dir.getRoot().equals(module.getRoot())) continue; // another drive or computer
                out.add(module.toString().endsWith(".xml") ? module.getParent() : module);
            } catch (InvalidPathException e) {
                // no path, so no folder
            }
        }
        // Maven 4 takes the folders next to a POM that names no subprojects
        if (pom.contains("/POM/4.1.0") && pom.contains("<packaging>pom<") && !MODULE.matcher(pom).find()) {
            try (Stream<Path> below = Files.list(dir)) {
                below.filter(d -> NetworkPaths.isFile(d.resolve("pom.xml"))).forEach(out::add);
            } catch (IOException e) {
                // the last run may know them
            }
        }
        return out;
    }

    /** Empty if there is no such file or it cannot be read. */
    private static String text(Path file) {
        if (!NetworkPaths.isFile(file)) return "";
        try {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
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

    public static boolean hasBuildFiles(Path d) {
        return isGradle(d) || NetworkPaths.isFile(d.resolve("pom.xml"));
    }

    /** Certainly none: false also when the directory cannot be read. A link counts, wherever it leads. */
    public static boolean hasNoBuildFiles(Path d) {
        return BUILD_FILES.stream()
                .allMatch(f -> Files.notExists(d.resolve(f), LinkOption.NOFOLLOW_LINKS));
    }

    private static boolean hasSettings(Path d) {
        return NetworkPaths.isFile(d.resolve("settings.gradle")) || NetworkPaths.isFile(d.resolve("settings.gradle.kts"));
    }

    public static boolean isGradle(Path d) {
        return hasSettings(d)
                || NetworkPaths.isFile(d.resolve("build.gradle"))
                || NetworkPaths.isFile(d.resolve("build.gradle.kts"));
    }

    static BuildRoot.Kind kindOf(Path d) {
        return isGradle(d) ? BuildRoot.Kind.GRADLE : BuildRoot.Kind.MAVEN;
    }
}
