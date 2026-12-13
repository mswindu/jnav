package dev.jnav.config;

import dev.jnav.util.Dirs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Directories where jnav may run Gradle/Maven. Running a build executes the project's build code,
 * so it happens only inside directories the user trusted explicitly, with {@code jnav init} or {@code jnav trust}.
 */
public final class Trust {
    private Trust() {}

    public static Path file() {
        return Dirs.configDir().resolve("trusted.txt");
    }

    public static List<Path> list() {
        List<Path> out = new ArrayList<>();
        Path f = file();
        if (!Files.isRegularFile(f)) return out;
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (!s.isEmpty() && !s.startsWith("#")) out.add(Path.of(s));
            }
        } catch (IOException ignored) {
            // unreadable list means nothing is trusted
        }
        return out;
    }

    public static boolean isTrusted(Path dir) {
        Path d = canonical(dir);
        for (Path t : list()) {
            if (d.startsWith(canonical(t))) return true;
        }
        return false;
    }

    /**
     * Why trusting this directory would cover far more than a project (the home directory, a drive, Downloads), or null.
     * Judged by the path alone: walking such a directory can take minutes.
     */
    public static String tooBroad(Path dir) {
        List<Path> oneDrives = new ArrayList<>();
        for (String name : List.of("OneDrive", "OneDriveConsumer", "OneDriveCommercial")) {
            String v = System.getenv(name);
            if (v != null && !v.isBlank()) oneDrives.add(Path.of(v));
        }
        return tooBroad(dir, Dirs.home(), Path.of(System.getProperty("java.io.tmpdir")), oneDrives);
    }

    static String tooBroad(Path dir, Path home, Path temp, List<Path> oneDrives) {
        Path d = canonical(dir);
        if (d.getParent() == null) return "it is the root of a drive";
        Map<Path, String> shared = new LinkedHashMap<>();
        shared.put(home, "home directory");
        shared.put(temp, "temporary directory");
        for (Path o : oneDrives) shared.put(o, "OneDrive folder");
        for (Path parent : concat(home, oneDrives)) {
            for (String name : List.of("Desktop", "Documents", "Downloads")) shared.put(parent.resolve(name), name + " folder");
        }
        for (Map.Entry<Path, String> e : shared.entrySet()) {
            Path p = canonical(e.getKey());
            if (p.equals(d)) return "it is your " + e.getValue();
            if (p.startsWith(d)) return "it holds your " + e.getValue();
        }
        return null;
    }

    private static List<Path> concat(Path first, List<Path> rest) {
        List<Path> all = new ArrayList<>(rest);
        all.add(0, first);
        return all;
    }

    /** The directory as an argument of a command to copy: in cmd the backslash of {@code "C:\"} would escape the quote. */
    public static String quoted(Path dir) {
        String s = dir.toString();
        return '"' + (s.endsWith("\\") ? s.substring(0, s.length() - 1) + '/' : s) + '"';
    }

    /** Trusts the directory and everything below it; refuses a {@link #tooBroad} one. */
    public static Path add(Path dir) throws IOException {
        String reason = tooBroad(dir);
        if (reason != null) throw new IOException(canonical(dir) + " cannot be trusted: " + reason);
        return addEvenIfTooBroad(dir);
    }

    public static Path addEvenIfTooBroad(Path dir) throws IOException {
        Path d = canonical(dir);
        Set<String> entries = new LinkedHashSet<>();
        for (Path p : list()) entries.add(p.toString());
        entries.add(d.toString());
        save(entries);
        return d;
    }

    public static boolean remove(Path dir) throws IOException {
        Path d = canonical(dir);
        Set<String> entries = new LinkedHashSet<>();
        boolean removed = false;
        for (Path p : list()) {
            if (canonical(p).equals(d)) removed = true;
            else entries.add(p.toString());
        }
        save(entries);
        return removed;
    }

    private static void save(Set<String> entries) throws IOException {
        Path f = file();
        Files.createDirectories(f.getParent());
        List<String> lines = new ArrayList<>();
        lines.add("# Directories where jnav may run Gradle/Maven (managed by `jnav init`, `jnav trust` and `jnav untrust`).");
        lines.addAll(entries);
        Files.write(f, lines, StandardCharsets.UTF_8);
    }

    public static Path canonical(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        try {
            return abs.toRealPath();
        } catch (IOException e) {
            return abs;
        }
    }
}
