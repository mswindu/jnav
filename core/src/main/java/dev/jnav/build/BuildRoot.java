package dev.jnav.build;

import dev.jnav.config.Trust;
import dev.jnav.util.Dirs;
import dev.jnav.util.NetworkPaths;

import java.nio.file.Path;

public record BuildRoot(Path dir, Kind kind) {
    public enum Kind { GRADLE, MAVEN }

    public String label() {
        return kind == Kind.GRADLE ? "Gradle" : "Maven";
    }

    /**
     * The script {@code gradlew} or {@code mvnw} of the build in {@code dir}, or null. An included build or a sample mostly has
     * none: then the nearest one above, as its developers start it, if the user trusts that directory too.
     */
    static Path wrapper(Path dir, String unixName, String windowsName) {
        Path script = nearest(dir, Dirs.isWindows() ? windowsName : unixName);
        return script == null || script.startsWith(dir) || Trust.isTrusted(script.getParent()) ? script : null;
    }

    /** The file in {@code dir} or in the nearest directory above that has it, or null. */
    static Path nearest(Path dir, String file) {
        for (Path d = dir; d != null; d = d.getParent()) {
            if (NetworkPaths.isFile(d.resolve(file))) return d.resolve(file);
        }
        return null;
    }
}
