package dev.jnav.util;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Per-user directories for cache and config, following each OS's conventions. */
public final class Dirs {
    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);

    private Dirs() {}

    public static boolean isWindows() {
        return OS.contains("win");
    }

    public static boolean isMac() {
        return OS.contains("mac");
    }

    private static String env(String name) {
        return value(System::getenv, name);
    }

    private static String value(UnaryOperator<String> env, String name) {
        String v = env.apply(name);
        return v == null || v.isBlank() ? null : v.trim();
    }

    /**
     * A path the user typed, with a leading {@code ~} as the home directory: PowerShell and cmd pass {@code ~} to
     * programs as is. {@code ~user} is not expanded; a backslash after {@code ~} counts only on Windows.
     */
    public static Path userPath(String p) {
        if (p.equals("~")) return home();
        if (p.startsWith("~/") || isWindows() && p.startsWith("~\\")) {
            String rest = p.substring(2).replaceFirst("^[/\\\\]+", ""); // ~//x is not /x
            return rest.isEmpty() ? home() : home().resolve(rest);
        }
        return Path.of(p);
    }

    public static Path home() {
        return Path.of(System.getProperty("user.home"));
    }

    /** The launcher has the same rules (cacheDir in npm/bin/jnav.js): cache-dirs.json of the tests holds both to them. */
    public static Path cacheDir() {
        return cacheDir(System::getenv, home());
    }

    static Path cacheDir(UnaryOperator<String> env, Path home) {
        String v = value(env, "JNAV_CACHE_DIR");
        if (v != null) return Path.of(v);
        v = value(env, "JNAV_HOME");
        if (v != null) return Path.of(v, "cache");
        if (isWindows()) {
            String local = value(env, "LOCALAPPDATA");
            Path base = local != null ? Path.of(local) : home.resolve("AppData").resolve("Local");
            return base.resolve("jnav").resolve("cache");
        }
        if (isMac()) return home.resolve("Library").resolve("Caches").resolve("jnav");
        String xdg = value(env, "XDG_CACHE_HOME");
        return (xdg != null ? Path.of(xdg) : home.resolve(".cache")).resolve("jnav");
    }

    /**
     * Closes the cache and config directories to other users of the computer (Linux, macOS; on Windows they lie in the
     * user's profile): build logs and the values of {@code jnav maven --env} are there. An existing directory that the
     * user chose with JNAV_CACHE_DIR keeps its permissions.
     */
    public static void protect() {
        try {
            Path cache = cacheDir();
            if (env("JNAV_CACHE_DIR") == null || !Files.exists(cache)) createPrivate(cache);
            if (Files.isDirectory(configDir())) createPrivate(configDir());
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot restrict the access to jnav's directories", e); // jnav works all the same
        }
    }

    /**
     * Creates the directory, or takes an existing one, with access for its owner only where the system has such permissions.
     * An existing one may refuse (a Docker volume of another user, a FAT drive): it is used as it is.
     */
    public static void createPrivate(Path dir) throws IOException {
        if (!hasPosixPermissions()) {
            Files.createDirectories(dir);
            return;
        }
        Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rwx------");
        Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(ownerOnly));
        restrict(dir, ownerOnly);
    }

    /** Best effort: jnav has to work also where the permissions cannot be changed. */
    public static void restrict(Path p, Set<PosixFilePermission> permissions) {
        try {
            if (!Files.getPosixFilePermissions(p).equals(permissions)) Files.setPosixFilePermissions(p, permissions);
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot restrict the access to " + p, e);
        }
    }

    public static boolean hasPosixPermissions() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    public static Path configDir() {
        String v = env("JNAV_HOME");
        if (v != null) return Path.of(v, "config");
        if (isWindows()) {
            String roaming = env("APPDATA");
            Path base = roaming != null ? Path.of(roaming) : home().resolve("AppData").resolve("Roaming");
            return base.resolve("jnav");
        }
        if (isMac()) return home().resolve("Library").resolve("Application Support").resolve("jnav");
        String xdg = env("XDG_CONFIG_HOME");
        return (xdg != null ? Path.of(xdg) : home().resolve(".config")).resolve("jnav");
    }
}
