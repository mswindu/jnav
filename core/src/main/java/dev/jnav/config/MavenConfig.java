package dev.jnav.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import dev.jnav.util.Dirs;
import dev.jnav.util.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Maven options the user set for directories with {@code jnav maven}, stored in the config dir
 * (never in the project). Normally empty: jnav detects the setup itself. An entry applies to every
 * build below its directory; for each field the deepest entry that sets it wins.
 */
public final class MavenConfig {
    /**
     * Fields are null when not set. {@code args} are extra Maven arguments, one per element; {@code env} are
     * environment variables for Maven (stored in plain text: prefer the system environment for secrets).
     */
    public record Entry(String settings, String globalSettings, String localRepo, String home,
                        String pluginVersion, List<String> args, Boolean compile, Map<String, String> env) {
        public static final Entry EMPTY = new Entry(null, null, null, null, null, null, null, null);

        public Entry(String settings, String globalSettings, String localRepo, String home,
                     String pluginVersion, List<String> args, Boolean compile) {
            this(settings, globalSettings, localRepo, home, pluginVersion, args, compile, null);
        }

        public boolean isEmpty() {
            // args = [] is not empty: it clears the arguments inherited from a parent directory (--no-args)
            return settings == null && globalSettings == null && localRepo == null && home == null
                    && pluginVersion == null && args == null && compile == null && env == null;
        }

        /** This entry with the fields that {@code deeper} sets replaced. */
        public Entry overlay(Entry deeper) {
            return new Entry(
                    deeper.settings != null ? deeper.settings : settings,
                    deeper.globalSettings != null ? deeper.globalSettings : globalSettings,
                    deeper.localRepo != null ? deeper.localRepo : localRepo,
                    deeper.home != null ? deeper.home : home,
                    deeper.pluginVersion != null ? deeper.pluginVersion : pluginVersion,
                    deeper.args != null ? deeper.args : args,
                    deeper.compile != null ? deeper.compile : compile,
                    mergeEnv(env, deeper.env));
        }

        /**
         * Variables of {@code deeper} replace those here; an empty map clears all. An empty value is kept as
         * a marker: it unsets the variable, also one inherited from a parent directory (see {@link #forDir}).
         */
        private static Map<String, String> mergeEnv(Map<String, String> base, Map<String, String> deeper) {
            if (deeper == null) return base;
            if (deeper.isEmpty()) return Map.of();
            Map<String, String> out = new TreeMap<>(base == null ? Map.of() : base);
            out.putAll(deeper);
            return out;
        }
    }

    /** The merged options for a build directory and, per field, the directory whose entry set it. */
    public record Effective(Entry entry, Map<String, Path> origin) {}

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private MavenConfig() {}

    public static Path file() {
        return Dirs.configDir().resolve("maven.json");
    }

    /** All entries by canonical directory. */
    public static Map<String, Entry> all() {
        Path f = file();
        Map<String, Entry> out = new TreeMap<>();
        if (!Files.isRegularFile(f)) return out;
        try {
            Map<String, Entry> m = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8),
                    new TypeToken<Map<String, Entry>>() {}.getType());
            if (m != null) m.forEach((k, v) -> { if (k != null && v != null) out.put(k, v); });
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot read " + f, e);
        }
        return out;
    }

    public static Effective forDir(Path dir) {
        Path d = Trust.canonical(dir);
        List<Map.Entry<Path, Entry>> matching = new ArrayList<>();
        for (Map.Entry<String, Entry> e : all().entrySet()) {
            Path p = Trust.canonical(Path.of(e.getKey()));
            if (d.startsWith(p)) matching.add(Map.entry(p, e.getValue()));
        }
        matching.sort(Comparator.comparingInt(e -> e.getKey().getNameCount()));
        Entry merged = Entry.EMPTY;
        Map<String, Path> origin = new TreeMap<>();
        for (Map.Entry<Path, Entry> e : matching) {
            Entry x = e.getValue();
            merged = merged.overlay(x);
            if (x.settings != null) origin.put("settings", e.getKey());
            if (x.globalSettings != null) origin.put("globalSettings", e.getKey());
            if (x.localRepo != null) origin.put("localRepo", e.getKey());
            if (x.home != null) origin.put("home", e.getKey());
            if (x.pluginVersion != null) origin.put("pluginVersion", e.getKey());
            if (x.args != null) origin.put("args", e.getKey());
            if (x.compile != null) origin.put("compile", e.getKey());
            if (x.env != null) origin.put("env", e.getKey());
        }
        if (merged.env() != null) {
            Map<String, String> env = new TreeMap<>();
            merged.env().forEach((k, v) -> { if (v != null && !v.isEmpty()) env.put(k, v); });
            merged = new Entry(merged.settings(), merged.globalSettings(), merged.localRepo(), merged.home(),
                    merged.pluginVersion(), merged.args(), merged.compile(), env);
        }
        return new Effective(merged, origin);
    }

    /** Applies the fields set in {@code changes} to the entry of the directory; returns the new entry. */
    public static Entry update(Path dir, Entry changes) throws IOException {
        String key = Trust.canonical(dir).toString();
        Map<String, Entry> m = all();
        Entry e = m.getOrDefault(key, Entry.EMPTY).overlay(changes);
        if (e.isEmpty()) m.remove(key);
        else m.put(key, e);
        save(m);
        return e;
    }

    public static boolean reset(Path dir) throws IOException {
        Map<String, Entry> m = all();
        boolean removed = m.remove(Trust.canonical(dir).toString()) != null;
        if (removed) save(m);
        return removed;
    }

    private static void save(Map<String, Entry> m) throws IOException {
        Path f = file();
        Dirs.createPrivate(f.getParent());
        if (Dirs.hasPosixPermissions()) {
            // --env values may be secrets: owner-only, before they are in the file
            Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rw-------");
            if (Files.exists(f)) Files.setPosixFilePermissions(f, ownerOnly);
            else Files.createFile(f, PosixFilePermissions.asFileAttribute(ownerOnly));
        }
        Files.writeString(f, GSON.toJson(m), StandardCharsets.UTF_8);
    }
}
