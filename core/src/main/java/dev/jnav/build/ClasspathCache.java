package dev.jnav.build;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;
import dev.jnav.util.PathText;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Jar lists per build, shared by all jnav processes on the machine.
 * {@code <key>.json} is exact for the current build files, wherever a copy of the build lies (git worktrees and clones
 * share it); {@code <key>@<root>.json} holds a list that depends on files outside its build and is not shared;
 * {@code last-<root>.json} is the last good list for a build root, used when a new resolution fails or is not allowed.
 */
public final class ClasspathCache {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    /** A partial list (some configurations failed, e.g. the repository was down) is trusted this long. */
    public static final long PARTIAL_TTL_MS = 30 * 60_000L;
    /** File locks are per JVM: threads of this process must also be kept apart (OverlappingFileLockException). */
    private static final Map<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private ClasspathCache() {}

    public static Path dir() {
        return Dirs.cacheDir().resolve("classpath");
    }

    public static Path workDir(String key) {
        return dir().resolve("work-" + key);
    }

    /**
     * Exact list for the key, as seen from {@code root}; a partial list only while it is fresh, so a short repository
     * outage is retried. The key does not depend on where a build lies, so the list may come from another copy of
     * the build (a git worktree, a clone): paths inside that copy are moved to this one, and a jar this copy does not
     * have makes it a miss, unless the build names it by file ({@link ResolvedBuild#absentJars}). A list marked
     * {@link ResolvedBuild#local} is kept apart and served only to its own root.
     */
    public static ResolvedBuild load(String key, BuildRoot root) {
        ResolvedBuild shared = fresh(read(dir().resolve(key + ".json")));
        ResolvedBuild b = shared == null || shared.local() && !sameRoot(shared, root) ? null : forRoot(shared, root);
        if (b == null) b = forRoot(fresh(read(dir().resolve(key + "@" + rootId(root.dir()) + ".json"))), root);
        return b;
    }

    public static ResolvedBuild loadLast(BuildRoot root) {
        return forRoot(read(lastFile(root.dir())), root);
    }

    /** The last list of the build in this directory as it was stored, or null: nobody checked that its jars still exist. */
    static ResolvedBuild last(Path dir) {
        return read(lastFile(dir));
    }

    private static Path lastFile(Path root) {
        return dir().resolve("last-" + rootId(root) + ".json");
    }

    public static void store(BuildRoot root, ResolvedBuild b) {
        String json = json(root, b);
        write(dir().resolve(b.key() + (b.local() ? "@" + rootId(root.dir()) : "") + ".json"), json);
        write(lastFile(root.dir()), json);
    }

    /**
     * Keeps a list another copy of the build resolved (already moved to {@code root} by {@link #load}) as this root's
     * last list, unless it is the last one already: when this copy's build files change later and it cannot resolve,
     * it keeps an outdated list instead of none.
     */
    public static void remember(BuildRoot root, ResolvedBuild b) {
        Path f = lastFile(root.dir());
        ResolvedBuild last = read(f);
        if (last != null && b.key().equals(last.key())) return;
        write(f, json(root, b));
    }

    private static String json(BuildRoot root, ResolvedBuild b) {
        return GSON.toJson(new ResolvedBuild(b.root(), b.key(), b.timestamp(), b.artifacts(), b.failures(), b.error(),
                b.notes(), b.javaRelease(), b.hint(), realPath(root.dir()), b.local(), b.projects(), b.includedBuilds()));
    }

    /** When the entry for the key last changed, or 0 if there is none: lets an untrusted build notice a new one. */
    public static long stamp(String key) {
        try {
            return Files.getLastModifiedTime(dir().resolve(key + ".json")).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    /** Runs the action under a machine-wide lock for the key: one resolution at a time per build. */
    public static <T> T withLock(String key, Callable<T> action) throws Exception {
        Files.createDirectories(dir());
        Path lockFile = dir().resolve(key + ".lock");
        ReentrantLock local = LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
        local.lock();
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            return action.call();
        } finally {
            local.unlock();
        }
    }

    private static String rootId(Path root) {
        return Hashing.of(root.toAbsolutePath().normalize().toString());
    }

    private static ResolvedBuild read(Path f) {
        if (!Files.isRegularFile(f)) return null;
        try {
            ResolvedBuild b = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), ResolvedBuild.class);
            return b == null || b.artifacts() == null ? null : b.withoutCredentials();
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot read cache entry " + f, e);
            return null;
        }
    }

    private static ResolvedBuild fresh(ResolvedBuild b) {
        if (b != null && b.partial() && System.currentTimeMillis() - b.timestamp() > PARTIAL_TTL_MS) return null;
        return b;
    }

    /**
     * The list as seen from {@code root}: paths inside the root that stored it (as given or with links resolved, as
     * build tools report them) are moved into {@code root}. Null if a jar is missing: the list is stale for this root.
     */
    private static ResolvedBuild forRoot(ResolvedBuild b, BuildRoot root) {
        if (b == null) return null;
        try {
            return moved(b, root);
        } catch (RuntimeException e) { // a damaged entry (invalid path, null element): resolve again
            Log.warn("cannot read cache entry " + b.key(), e);
            return null;
        }
    }

    private static ResolvedBuild moved(ResolvedBuild b, BuildRoot root) {
        Path to = root.dir().toAbsolutePath().normalize();
        List<Path> from = new ArrayList<>();
        if (!sameRoot(b, root)) {
            Path given = path(b.root());
            Path real = path(b.realRoot());
            if (given != null) from.add(given);
            if (real != null && !real.equals(given)) from.add(real);
        }
        List<Artifact> artifacts = new ArrayList<>(b.artifacts().size());
        for (Artifact a : b.artifacts()) {
            String jar = move(a.jar(), from, to);
            if (jar == null) return null;
            if (a.file()) { // it may be missing in one copy and not in another: whoever uses the list looks
                artifacts.add(jar.equals(a.jar()) ? a : new Artifact(a.coords(), jar, null, a.rank(), a.scope(), true));
                continue;
            }
            Path file = Path.of(jar);
            // the jar of a copy of the build, which may not be trusted, may lie behind a link to another computer
            boolean exists = (jar.equals(a.jar()) || !NetworkPaths.leadsAway(file, to)) && Files.isRegularFile(file);
            if (!exists) return null; // a jar disappeared: the list is stale
            String sources = move(a.sources(), from, to);
            // another build of the jar may know its sources: a dead path here would hide them
            if (sources != null && (!sources.equals(a.sources()) && NetworkPaths.leadsAway(Path.of(sources), to)
                    || !NetworkPaths.isFile(Path.of(sources)))) sources = null;
            artifacts.add(jar.equals(a.jar()) && Objects.equals(sources, a.sources())
                    ? a : new Artifact(a.coords(), jar, sources, a.rank(), a.scope()));
        }
        if (from.isEmpty()) {
            return artifacts.equals(b.artifacts()) ? b : new ResolvedBuild(b.root(), b.key(), b.timestamp(), artifacts,
                    b.failures(), b.error(), b.notes(), b.javaRelease(), b.hint(), b.realRoot(), b.local(), b.projects(), b.includedBuilds());
        }
        return new ResolvedBuild(to.toString(), b.key(), b.timestamp(), artifacts, texts(b.failures(), from, to),
                text(b.error(), from, to), texts(b.notes(), from, to), b.javaRelease(), text(b.hint(), from, to), null,
                b.local(), b.projects(), b.includedBuilds());
    }

    private static boolean sameRoot(ResolvedBuild b, BuildRoot root) {
        Path p = path(b.root());
        return p == null || p.equals(root.dir().toAbsolutePath().normalize());
    }

    private static Path path(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return Path.of(s).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static String realPath(Path dir) {
        try {
            return dir.toRealPath().toString();
        } catch (IOException e) {
            return null;
        }
    }

    private static String move(String file, List<Path> from, Path to) {
        if (file == null || from.isEmpty()) return file;
        Path p = path(file);
        if (p == null) return file;
        for (Path f : from) {
            if (p.startsWith(f)) return to.resolve(f.relativize(p)).toString();
        }
        return file;
    }

    private static List<String> texts(List<String> list, List<Path> from, Path to) {
        if (list == null) return null;
        List<String> out = new ArrayList<>(list.size());
        for (String s : list) out.add(text(s, from, to));
        return out;
    }

    private static String text(String s, List<Path> from, Path to) {
        if (s == null) return null;
        // through a marker: the new root may lie inside the old one's real path, and must not be moved twice
        String marker = "\u0000root\u0000";
        for (Path f : from) s = PathText.replaceRoot(s, f, marker);
        return s.replace(marker, to.toString());
    }

    private static void write(Path f, String content) {
        try {
            Files.createDirectories(f.getParent());
            // per thread too: two workspaces of one process may write the same root's last list
            Path tmp = f.resolveSibling(f.getFileName() + "." + ProcessHandle.current().pid() + "-"
                    + Thread.currentThread().threadId() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            for (int attempt = 0; ; attempt++) {
                try {
                    try {
                        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
                    }
                    return;
                } catch (IOException e) {
                    // Windows: the target may be open by another process for a moment
                    if (attempt >= 5) throw e;
                    Thread.sleep(50L * (attempt + 1));
                }
            }
        } catch (IOException | InterruptedException e) {
            Log.warn("cannot write cache entry " + f, e);
        }
    }
}
