package dev.jnav.config;

import dev.jnav.util.Dirs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Directories where jnav may run Gradle/Maven. Running a build executes the project's build code,
 * so it happens only inside directories the user trusted explicitly with {@code jnav trust}.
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

    public static Path add(Path dir) throws IOException {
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
        lines.add("# Directories where jnav may run Gradle/Maven (managed by `jnav trust` / `jnav untrust`).");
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
