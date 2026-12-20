package dev.jnav.build;

import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Cache key of a build's dependency list: hash of every file that can change the list.
 * Gradle: build scripts, properties (also {@code local.properties}), version catalogs, lock files, wrapper, buildSrc/build-logic;
 * the names of the jars in the build if a script takes whole directories of them.
 * Maven: all pom.xml, .mvn/, and the Maven setup (settings files, local repository, arguments; see {@link MavenSetup}).
 */
public final class BuildInputs {
    /** Bump when the resolution logic changes, so old cache entries are not reused. */
    private static final String GRADLE_RESOLVER_VERSION = "r4";
    private static final String MAVEN_RESOLVER_VERSION = "r3";
    /** {@code fileTree("libs")} and the like: a jar put there is a new dependency without a change of any build file. */
    private static final Pattern TAKES_DIRECTORIES = Pattern.compile("\\b(?:fileTree|asFileTree|listFiles|flatDir)\\b|\\.list\\(");
    /** Builds whose key was tied to their path, logged once per process: the key is computed on every check. */
    private static final Set<Path> TIED_LOGGED = ConcurrentHashMap.newKeySet();
    private static final Set<String> CODE_FOLDERS = Set.of("java", "kotlin", "groovy", "scala", "resources");
    private static final Set<String> SKIP = Set.of(".git", ".gradle", ".idea", "node_modules", "build", "target", "out");

    private BuildInputs() {}

    public static String key(BuildRoot root) {
        return key(root, gradleUserHome());
    }

    /**
     * The key depends on the contents of the build files, not on where the build lies: a git worktree or a clone with
     * the same build files shares the cached list ({@link ClasspathCache} moves paths inside the build to the copy).
     * Files outside the build that the build files refer to are not hashed: their paths go into the key instead, so
     * copies that see different files there get different keys (see {@link OutsidePaths}).
     */
    static String key(BuildRoot root, Path gradleUserHome) {
        Path dir = root.dir().toAbsolutePath().normalize();
        Set<String> outside = new TreeSet<>();
        Found found = collect(root, outside);
        String version = root.kind() == BuildRoot.Kind.GRADLE ? GRADLE_RESOLVER_VERSION : MAVEN_RESOLVER_VERSION;
        Hashing h = new Hashing().add(version).add(root.kind().name());
        // JAVA_HOME is deliberately not part of the key: an agent started from a GUI often has a different
        // environment than the terminal where the cache was warmed up.
        boolean takesDirectories = false;
        for (Path f : found.buildFiles) {
            h.add(root.dir().relativize(f).toString().replace('\\', '/'));
            try {
                byte[] bytes = Files.readAllBytes(f);
                h.add(bytes);
                String text = new String(bytes, StandardCharsets.UTF_8);
                OutsidePaths.scan(dir, f.toAbsolutePath().normalize(), text, outside);
                takesDirectories |= TAKES_DIRECTORIES.matcher(text).find();
            } catch (IOException e) {
                h.add("<unreadable>");
            }
        }
        if (outside.remove(OutsidePaths.UNKNOWN)) {
            if (TIED_LOGGED.add(dir)) {
                Log.info("cache key of " + dir + " is tied to its path: its build files refer to files outside it");
            }
            h.add("root=" + dir);
        }
        for (String target : outside) h.add("outside=" + target);
        if (root.kind() == BuildRoot.Kind.MAVEN) {
            try {
                h.add(MavenSetup.forKey(root.dir()).fingerprint());
            } catch (RuntimeException e) {
                // Never let an odd setting break every request: fall back to the raw inputs.
                Log.warn("cannot read the Maven setup of " + root.dir(), e);
                h.add("setup-error");
                String env = System.getenv("MAVEN_ARGS");
                h.add(env == null ? "" : env);
                h.add("root=" + dir);
            }
            return h.hex();
        }
        // only then: a jar downloaded into one checkout must not cost the others the shared list
        if (takesDirectories) {
            for (Path src : found.sourceFolders) addJars(root.dir(), src, found.jars);
            found.jars.sort(null);
            for (String jar : found.jars) h.add("jar=" + jar);
        }
        Path userFile = gradleUserHome.resolve("gradle.properties");
        try {
            h.add(Files.isRegularFile(userFile) ? Files.readAllBytes(userFile) : new byte[0]);
        } catch (IOException e) {
            h.add("<unreadable>");
        }
        return h.hex();
    }

    /** Like Gradle: {@code GRADLE_USER_HOME}, else {@code ~/.gradle}. */
    private static Path gradleUserHome() {
        String env = System.getenv("GRADLE_USER_HOME");
        if (env != null && !env.isBlank()) {
            try {
                return Path.of(env);
            } catch (InvalidPathException ignored) {
                // fall through to the default
            }
        }
        return Dirs.home().resolve(".gradle");
    }

    /**
     * What one walk through a build finds.
     *
     * @param jars          paths from the root, without those the build itself makes ({@link #SKIP}) or that lie in {@code src}
     * @param sourceFolders the {@code src} folders, which were not entered
     */
    private record Found(List<Path> buildFiles, List<String> jars, List<Path> sourceFolders) {}

    /** The build files are sorted; a link found on the way adds {@link OutsidePaths#UNKNOWN} to {@code outside}. */
    private static Found collect(BuildRoot root, Set<String> outside) {
        Found found = new Found(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        boolean gradle = root.kind() == BuildRoot.Kind.GRADLE;
        try {
            Files.walkFileTree(root.dir(), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root.dir())) return FileVisitResult.CONTINUE;
                    String name = dir.getFileName().toString();
                    if (SKIP.contains(name)) return FileVisitResult.SKIP_SUBTREE;
                    if (name.equals("src") && !inBuildLogic(root.dir().relativize(dir))) {
                        found.sourceFolders.add(dir);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    // another git worktree kept inside this one (.claude/worktrees/x): a copy, not part of this build
                    if (isWorktree(dir)) return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    Path rel = root.dir().relativize(file);
                    String name = file.getFileName().toString();
                    boolean take = gradle
                            ? name.endsWith(".gradle") || name.endsWith(".gradle.kts") || name.equals("gradle.properties")
                              || name.endsWith(".versions.toml") || name.equals("gradle-wrapper.properties")
                              || name.endsWith(".lockfile") || name.equals("local.properties")
                              || inBuildLogic(rel)
                            : name.equals("pom.xml") || rel.toString().replace('\\', '/').startsWith(".mvn/");
                    boolean foreign = attrs.isSymbolicLink() && NetworkPaths.isForeignLink(file);
                    // not a link to a device, which has no end
                    if (take && !foreign && Files.isRegularFile(file)) found.buildFiles.add(file);
                    if (isJar(file)) found.jars.add(relative(root.dir(), file));
                    // A linked build file or directory (a module kept elsewhere) can lead outside, and the walk does not
                    // follow links: the copies may see different files there.
                    if (foreign || attrs.isSymbolicLink() && (take || Files.isDirectory(file)) && leadsOutside(root.dir(), file)) {
                        outside.add(OutsidePaths.UNKNOWN);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // partial list still gives a usable key
        }
        found.buildFiles.sort(null);
        return found;
    }

    /**
     * Adds the jars in a {@code src} folder, as in {@code src/main/webapp/WEB-INF/lib}. Not those in the folders of sources
     * and resources: they hold most files of a project, and their jars are no dependencies.
     */
    private static void addJars(Path root, Path src, List<String> out) {
        try {
            Files.walkFileTree(src, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    Path rel = src.relativize(dir);
                    boolean code = rel.getNameCount() == 2 && CODE_FOLDERS.contains(rel.getName(1).toString());
                    return code ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (isJar(file)) out.add(relative(root, file));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // partial list still gives a usable key
        }
    }

    /** Not the wrapper's: it is often left out of the repository. */
    private static boolean isJar(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".jar") && !name.equals("gradle-wrapper.jar");
    }

    private static String relative(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    /** A linked worktree has a {@code .git} file pointing into {@code .git/worktrees/} of its repository. */
    private static boolean isWorktree(Path dir) {
        Path git = dir.resolve(".git");
        if (!NetworkPaths.isFile(git)) return false;
        try {
            String s = Files.readString(git, StandardCharsets.UTF_8).replace('\\', '/');
            return s.startsWith("gitdir:") && s.contains("/worktrees/");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean leadsOutside(Path root, Path link) {
        try {
            return !link.toRealPath().startsWith(root.toRealPath());
        } catch (IOException e) {
            return true; // a dangling link: nothing to read now, but a copy may have it
        }
    }

    private static boolean inBuildLogic(Path rel) {
        for (Path part : rel) {
            String s = part.toString();
            if (s.equals("buildSrc") || s.equals("build-logic")) return true;
        }
        return false;
    }
}
