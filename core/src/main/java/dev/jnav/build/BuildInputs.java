package dev.jnav.build;

import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Log;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Cache key of a build's dependency list: hash of every file that can change the list.
 * Gradle: build scripts, properties, version catalogs, lock files, wrapper, buildSrc/build-logic.
 * Maven: all pom.xml, .mvn/, and the Maven setup (settings files, local repository, arguments; see {@link MavenSetup}).
 */
public final class BuildInputs {
    /** Bump when the resolution logic changes, so old cache entries are not reused. */
    static final String RESOLVER_VERSION = "r3";
    private static final Set<String> SKIP = Set.of(".git", ".gradle", ".idea", "node_modules", "build", "target", "out");

    private BuildInputs() {}

    public static String key(BuildRoot root) {
        List<Path> files = collect(root);
        Hashing h = new Hashing().add(RESOLVER_VERSION).add(root.kind().name())
                .add(root.dir().toAbsolutePath().normalize().toString());
        // JAVA_HOME is deliberately not part of the key: an agent started from a GUI often has a different
        // environment than the terminal where the cache was warmed up.
        for (Path f : files) {
            h.add(root.dir().relativize(f).toString().replace('\\', '/'));
            try {
                h.add(Files.readAllBytes(f));
            } catch (IOException e) {
                h.add("<unreadable>");
            }
        }
        if (root.kind() == BuildRoot.Kind.MAVEN) {
            try {
                h.add(MavenSetup.detect(root.dir()).fingerprint());
            } catch (RuntimeException e) {
                // Never let an odd setting break every request: fall back to the raw inputs.
                Log.warn("cannot read the Maven setup of " + root.dir(), e);
                h.add("setup-error");
                String env = System.getenv("MAVEN_ARGS");
                h.add(env == null ? "" : env);
            }
            return h.hex();
        }
        Path userFile = Dirs.home().resolve(".gradle").resolve("gradle.properties");
        try {
            h.add(Files.isRegularFile(userFile) ? Files.readAllBytes(userFile) : new byte[0]);
        } catch (IOException e) {
            h.add("<unreadable>");
        }
        return h.hex();
    }

    static List<Path> collect(BuildRoot root) {
        List<Path> out = new ArrayList<>();
        boolean gradle = root.kind() == BuildRoot.Kind.GRADLE;
        try {
            Files.walkFileTree(root.dir(), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root.dir())) return FileVisitResult.CONTINUE;
                    String name = dir.getFileName().toString();
                    if (SKIP.contains(name)) return FileVisitResult.SKIP_SUBTREE;
                    if (name.equals("src") && !inBuildLogic(root.dir().relativize(dir))) return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    Path rel = root.dir().relativize(file);
                    String name = file.getFileName().toString();
                    boolean take = gradle
                            ? name.endsWith(".gradle") || name.endsWith(".gradle.kts") || name.equals("gradle.properties")
                              || name.endsWith(".versions.toml") || name.equals("gradle-wrapper.properties")
                              || name.endsWith(".lockfile")
                              || inBuildLogic(rel)
                            : name.equals("pom.xml") || rel.toString().replace('\\', '/').startsWith(".mvn/");
                    if (take) out.add(file);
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
        out.sort(null);
        return out;
    }

    private static boolean inBuildLogic(Path rel) {
        for (Path part : rel) {
            String s = part.toString();
            if (s.equals("buildSrc") || s.equals("build-logic")) return true;
        }
        return false;
    }
}
