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
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Cache key of a build's dependency list: hash of every file that can change the list.
 * Gradle: build scripts, properties (also {@code local.properties}), version catalogs, lock files, wrapper, buildSrc/build-logic
 * and the code of plugins in other included builds, files of data that a script reads; the names of the jars in the build if a
 * script takes whole directories of them.
 * Maven: all pom.xml and other POMs they name, .mvn/, and the Maven setup (settings files, local repository, arguments; see
 * {@link MavenSetup}).
 * A file that is missing here makes jnav say that a dependency just added does not exist; a file that changes often without
 * need runs the build tool, which can take minutes, each time.
 */
public final class BuildInputs {
    /** Bump when the resolution logic changes, so old cache entries are not reused. */
    private static final String GRADLE_RESOLVER_VERSION = "r6";
    private static final String MAVEN_RESOLVER_VERSION = "r4";
    /** {@code fileTree("libs")} and the like: a jar put there is a new dependency without a change of any build file. */
    private static final Pattern TAKES_DIRECTORIES = Pattern.compile("\\b(?:fileTree|asFileTree|listFiles|flatDir)\\b|\\.list\\(");
    /** Builds whose key was tied to their path, logged once per process: the key is computed on every check. */
    private static final Set<Path> TIED_LOGGED = ConcurrentHashMap.newKeySet();
    private static final Set<String> CODE_FOLDERS = Set.of("java", "kotlin", "groovy", "scala", "resources");
    private static final Set<String> SKIP = Set.of(".git", ".gradle", ".kotlin", ".idea", "node_modules", "build", "target", "out");
    /** What a build makes, unless the folder has a build file: a module may have such a name, as {@code tools/build}. */
    private static final Set<String> OUTPUT = Set.of("build", "target", "out");

    private static final String DATA = "\\.(?:properties|json|toml|ya?ml)";
    private static final Pattern DATA_FILE = Pattern.compile(".*" + DATA);
    private static final Pattern SCRIPT = Pattern.compile(".*\\.(?:gradle|kts|kt|java|groovy)");
    /** A script that reads files of data. Others only pass their names on, as the configuration of a linter. */
    private static final Pattern READS_DATA = Pattern.compile("JsonSlurper|YamlSlurper|ObjectMapper|\\bProperties\\s*\\(|\\.load\\s*\\("
            + "|\\.text\\b|readText|readLines|fileContents|[iI]nputStream|withReader");
    /** A script that writes files, as one that counts up a version in {@code version.properties} each time it runs. */
    private static final Pattern WRITES_DATA = Pattern.compile("\\.store\\s*\\(|\\.write\\w*\\s*\\(|[wW]riter\\b"
            + "|(?<!ByteArray)OutputStream|\\boutputStream|\\.text\\s*=(?!=)|\\.setText\\s*\\(");
    /** {@code "gradle/versions.json"}, {@code "$rootDir/versions.json"}. */
    private static final Pattern NAMED_DATA = Pattern.compile("[\"'](?:\\$\\{?[\\w.]+}?/)?([^\"'$\\r\\n]{1,200}" + DATA + ")[\"']");
    private static final Pattern INCLUDED_BUILD = Pattern.compile("\\bincludeBuild\\s*\\(?\\s*[\"']([^\"'$\\r\\n]+)[\"']");
    /** The build script of a module with Gradle plugins, also of script plugins ({@code src/main/kotlin/x.gradle.kts}). */
    private static final Pattern MAKES_PLUGINS = Pattern.compile("kotlin-dsl|plugins\\.kotlin\\.dsl|(?:java|groovy)-gradle-plugin"
            + "|\\bgradlePlugin\\b|gradleApi\\(\\)|gradleKotlinDsl\\(\\)");
    /** Not data: whether a script counts it up is not known for a file outside. */
    private static final Pattern GRADLE_FILE = Pattern.compile(".*\\.(?:gradle|kts|versions\\.toml)|(?:gradle|versions)\\.properties");
    private static final Pattern NAMED_POM = Pattern.compile("<(?:module|relativePath)>([^<]+)</");
    /** Build files looked for in a folder outside the build. */
    private static final List<String> BUILD_FILES = List.of("pom.xml", "settings.gradle", "settings.gradle.kts", "build.gradle",
            "build.gradle.kts", "gradle.properties", "gradle/libs.versions.toml");
    /** Larger files of data hold no versions of dependencies, and the key is computed every few seconds. */
    private static final long MAX_DATA_BYTES = 1 << 20;

    private BuildInputs() {}

    public static String key(BuildRoot root) {
        return key(root, gradleUserHome());
    }

    /**
     * The key depends on the contents of the build files, not on where the build lies: a git worktree or a clone with
     * the same build files shares the cached list ({@link ClasspathCache} moves paths inside the build to the copy).
     * What the build files name outside the build goes into the key with its path, so copies that see different files
     * there get different keys (see {@link OutsidePaths}), and with its content if it is a build file.
     */
    static String key(BuildRoot root, Path gradleUserHome) {
        Path dir = root.dir().toAbsolutePath().normalize();
        Set<String> outside = new TreeSet<>();
        Found found = collect(root, outside);
        String version = root.kind() == BuildRoot.Kind.GRADLE ? GRADLE_RESOLVER_VERSION : MAVEN_RESOLVER_VERSION;
        Hashing h = new Hashing().add(version).add(root.kind().name());
        // JAVA_HOME is deliberately not part of the key: an agent started from a GUI often has a different
        // environment than the terminal where the cache was warmed up.
        Contents contents = new Contents(dir, h, outside);
        contents.addAll(found.buildFiles);
        contents.addAll(contents.pluginCode(found.sourceFolders));
        contents.addAll(contents.data(found.gradleFolderData));
        if (root.kind() == BuildRoot.Kind.MAVEN) addParents(dir, outside);
        if (outside.remove(OutsidePaths.UNKNOWN)) {
            if (TIED_LOGGED.add(dir)) {
                Log.info("cache key of " + dir + " is tied to its path: its build files refer to files outside it");
            }
            h.add("root=" + dir);
        }
        for (String target : outside) {
            h.add("outside=" + target);
            for (Path f : buildFilesAt(Path.of(target), root.kind())) addContent(h, f);
        }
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
        if (contents.takesDirectories) {
            for (Path src : found.sourceFolders) addJars(root.dir(), src, found.jars);
            found.jars.sort(null);
            for (String jar : found.jars) h.add("jar=" + jar);
        }
        // a build without a wrapper is run with the one above it: another Gradle has another Kotlin and API for plugins
        Path wrapper = BuildRoot.nearest(dir, "gradle/wrapper/gradle-wrapper.properties");
        if (wrapper != null && !wrapper.startsWith(dir)) addContent(h, wrapper);
        Path userFile = gradleUserHome.resolve("gradle.properties");
        try {
            h.add(Files.isRegularFile(userFile) ? Files.readAllBytes(userFile) : new byte[0]);
        } catch (IOException e) {
            h.add("<unreadable>");
        }
        return h.hex();
    }

    /** A parent POM outside the build mostly has a parent too, whose versions this build inherits as well. */
    private static void addParents(Path root, Set<String> outside) {
        Deque<String> next = new ArrayDeque<>(outside);
        while (!next.isEmpty()) {
            String target = next.poll();
            if (target.equals(OutsidePaths.UNKNOWN)) continue;
            for (Path f : buildFilesAt(Path.of(target), BuildRoot.Kind.MAVEN)) {
                if (!f.toString().endsWith(".xml")) continue;
                Set<String> named = new TreeSet<>();
                try {
                    OutsidePaths.scan(root, f, new String(Files.readAllBytes(f), StandardCharsets.UTF_8), named);
                } catch (IOException e) {
                    continue; // the key says that it cannot be read
                }
                for (String n : named) if (outside.add(n)) next.add(n);
            }
        }
    }

    /** Adds build files to the key, and with them the files inside the build that they name. */
    private static final class Contents {
        private final Path root;
        private final Hashing key;
        private final Set<String> outside;
        /** Also those not read yet: most files that a POM names are build files of the build anyway. */
        private final Set<Path> known = new HashSet<>();
        private final Set<Path> pluginModules = new HashSet<>();
        /** Builds in folders below the root: only their plugins can be applied to this build, not those of its own modules. */
        private final Set<Path> nestedBuilds = new HashSet<>();
        /** What the scripts read, sorted. */
        private final Set<Path> dataRead = new TreeSet<>();
        private final Set<Path> dataWritten = new HashSet<>();
        private boolean takesDirectories;

        Contents(Path root, Hashing key, Set<String> outside) {
            this.root = root;
            this.key = key;
            this.outside = outside;
        }

        void addAll(Collection<Path> files) {
            Deque<Path> next = new ArrayDeque<>();
            for (Path f : files) addNew(f.toAbsolutePath().normalize(), next);
            while (!next.isEmpty()) {
                Path f = next.poll();
                key.add(relative(root, f));
                byte[] bytes = addContent(key, f);
                if (bytes == null) continue;
                String text = new String(bytes, StandardCharsets.UTF_8);
                OutsidePaths.scan(root, f, text, outside);
                takesDirectories |= TAKES_DIRECTORIES.matcher(text).find();
                String name = f.getFileName().toString();
                if (name.endsWith(".xml")) addNamedPoms(f, text, next);
                if (!SCRIPT.matcher(name).matches()) continue;
                noteData(f, text);
                noteBuilds(f, name, text);
            }
        }

        private void addNew(Path file, Deque<Path> next) {
            if (known.add(file)) next.add(file);
        }

        private void noteBuilds(Path script, String name, String text) {
            Path folder = script.getParent();
            if (name.startsWith("settings.gradle") && !folder.equals(root)) nestedBuilds.add(folder);
            if (name.startsWith("build.gradle") && MAKES_PLUGINS.matcher(text).find()) pluginModules.add(folder);
            Matcher m = INCLUDED_BUILD.matcher(text);
            while (m.find()) {
                Path included = resolve(folder, m.group(1));
                if (included != null && !included.equals(root)) nestedBuilds.add(included);
            }
        }

        /** The sources of the plugins that included builds apply to this one; {@link #addAll} of the build files finds these builds. */
        List<Path> pluginCode(List<Path> sourceFolders) {
            List<Path> out = new ArrayList<>();
            for (Path src : sourceFolders) {
                Path folder = src.toAbsolutePath().normalize();
                if (!pluginModules.contains(folder.getParent()) || nestedBuilds.stream().noneMatch(folder::startsWith)) continue;
                try (Stream<Path> files = Files.walk(folder)) {
                    files.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).sorted().forEach(out::add);
                } catch (IOException | RuntimeException e) {
                    Log.warn("cannot list " + folder, e); // partial list still gives a usable key
                }
            }
            return out;
        }

        /** Those with a name of their own, and modules in folders that the walk through the build leaves out, as {@code src/tool}. */
        private void addNamedPoms(Path pom, String text, Deque<Path> next) {
            Matcher m = NAMED_POM.matcher(text);
            while (m.find()) {
                String name = m.group(1).trim().replace('\\', '/');
                Path p = resolve(pom.getParent(), name.endsWith(".xml") ? name : name + "/pom.xml");
                if (p != null && !known.contains(p) && isFileInside(p)) addNew(p, next);
            }
        }

        private void noteData(Path script, String text) {
            boolean writes = WRITES_DATA.matcher(text).find();
            if (!writes && !READS_DATA.matcher(text).find()) return;
            Matcher m = NAMED_DATA.matcher(text);
            while (m.find()) {
                // Gradle resolves the name against the project the script runs for, which is not known here
                for (Path base : List.of(script.getParent(), root)) {
                    Path p = resolve(base, m.group(1));
                    if (p == null) continue;
                    if (writes) {
                        dataWritten.add(p);
                    } else if (isFileInside(p) && !isInSkippedFolder(p) && isSmall(p)) {
                        dataRead.add(p);
                    }
                }
            }
        }

        /** In {@code src} lies what the code of a module is made of, as {@code src/main/openapi/shop.yaml}, not its versions. */
        private boolean isInSkippedFolder(Path file) {
            for (Path d = file.getParent(); !d.equals(root); d = d.getParent()) {
                if (d.endsWith("src") || isSkipped(d)) return true;
            }
            return false;
        }

        /**
         * The files of data that the scripts read, and those in the folder {@code gradle}; call it when all scripts were added.
         * Without those that a script writes: jnav's own run of Gradle may change them, and would so be the reason for the next.
         */
        Set<Path> data(List<Path> gradleFolderData) {
            for (Path f : gradleFolderData) dataRead.add(f.toAbsolutePath().normalize());
            dataRead.removeAll(dataWritten);
            return dataRead;
        }

        /** The name comes from a project the user may not trust: a path or a link to another computer is not opened. */
        private boolean isFileInside(Path p) {
            return p.startsWith(root) && !NetworkPaths.leadsAway(p, root) && Files.isRegularFile(p);
        }
    }

    /** Null if the name is no path. */
    private static Path resolve(Path base, String name) {
        try {
            return base.resolve(name).normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static boolean isSmall(Path file) {
        try {
            return Files.size(file) <= MAX_DATA_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    /** Adds the content and returns it, null if the file cannot be read. */
    private static byte[] addContent(Hashing key, Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            key.add(bytes);
            return bytes;
        } catch (IOException e) {
            key.add("<unreadable>");
            return null;
        }
    }

    /**
     * What the build files name outside the build, if it is a build file, or the build files directly in it if it is a folder. Not
     * a jar: the list has only its path, and it changes with each build of the project it belongs to.
     */
    private static List<Path> buildFilesAt(Path target, BuildRoot.Kind kind) {
        if (!target.isAbsolute()) return List.of(); // "../q:/x" on Windows: another drive
        // The target was reached from the root by a relative path, so it is on the same disk or share, but a link may lead away.
        if (NetworkPaths.leadsAway(target, target.getRoot())) return List.of();
        List<Path> files = new ArrayList<>();
        String name = target.getFileName() == null ? "" : target.getFileName().toString();
        if (kind == BuildRoot.Kind.MAVEN ? name.endsWith(".xml") : GRADLE_FILE.matcher(name).matches()) files.add(target);
        for (String f : BUILD_FILES) files.add(target.resolve(f));
        files.removeIf(f -> !NetworkPaths.isFile(f) || !isSmall(f));
        return files;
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
     * @param gradleFolderData files of data in the folder {@code gradle} at the root, where versions are often kept
     * @param jars          paths from the root, without those the build itself makes ({@link #SKIP}) or that lie in {@code src}
     * @param sourceFolders the {@code src} folders, which were not entered
     */
    private record Found(List<Path> buildFiles, List<Path> gradleFolderData, List<String> jars, List<Path> sourceFolders) {}

    /** The files and folders are sorted, but not the jars; a link found on the way adds {@link OutsidePaths#UNKNOWN} to {@code outside}. */
    private static Found collect(BuildRoot root, Set<String> outside) {
        Found found = new Found(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        boolean gradle = root.kind() == BuildRoot.Kind.GRADLE;
        try {
            Files.walkFileTree(root.dir(), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root.dir())) return FileVisitResult.CONTINUE;
                    String name = dir.getFileName().toString();
                    if (isSkipped(dir)) return FileVisitResult.SKIP_SUBTREE;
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
                              || name.equals("versions.properties") // of the plugin refreshVersions
                              || name.equals("verification-metadata.xml") && rel.startsWith("gradle")
                              || inBuildLogic(rel)
                            : name.equals("pom.xml") || rel.toString().replace('\\', '/').startsWith(".mvn/");
                    boolean data = gradle && !take && rel.startsWith("gradle") && DATA_FILE.matcher(name).matches();
                    boolean foreign = attrs.isSymbolicLink() && NetworkPaths.isForeignLink(file);
                    // not a link to a device, which has no end
                    if ((take || data) && !foreign && Files.isRegularFile(file)) (take ? found.buildFiles : found.gradleFolderData).add(file);
                    if (isJar(file)) found.jars.add(relative(root.dir(), file));
                    // A linked build file or directory (a module kept elsewhere) can lead outside, and the walk does not
                    // follow links: the copies may see different files there.
                    if (foreign || attrs.isSymbolicLink() && (take || data || Files.isDirectory(file)) && leadsOutside(root.dir(), file)) {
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
        found.sourceFolders.sort(null);
        return found;
    }

    private static boolean isSkipped(Path dir) {
        String name = dir.getFileName().toString();
        return SKIP.contains(name) && !(OUTPUT.contains(name) && BuildDiscovery.hasBuildFiles(dir));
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
    public static boolean isWorktree(Path dir) {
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
