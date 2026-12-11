package dev.jnav.util;

import java.nio.file.Path;
import java.util.Locale;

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

    static String env(String name) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? null : v;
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

    public static Path cacheDir() {
        String v = env("JNAV_CACHE_DIR");
        if (v != null) return Path.of(v);
        v = env("JNAV_HOME");
        if (v != null) return Path.of(v, "cache");
        if (isWindows()) {
            String local = env("LOCALAPPDATA");
            Path base = local != null ? Path.of(local) : home().resolve("AppData").resolve("Local");
            return base.resolve("jnav").resolve("cache");
        }
        if (isMac()) return home().resolve("Library").resolve("Caches").resolve("jnav");
        String xdg = env("XDG_CACHE_HOME");
        return (xdg != null ? Path.of(xdg) : home().resolve(".cache")).resolve("jnav");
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
