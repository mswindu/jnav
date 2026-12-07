package dev.jnav.build;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Log;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Jar lists per build, shared by all jnav processes on the machine.
 * {@code <key>.json} is exact for the current build files; {@code last-<root>.json} is the last
 * good list for a build root, used when a new resolution fails or is not allowed.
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

    /** Exact list for the key; a partial list only while it is fresh, so a short repository outage is retried. */
    public static ResolvedBuild load(String key) {
        ResolvedBuild b = read(dir().resolve(key + ".json"));
        if (b != null && b.partial() && System.currentTimeMillis() - b.timestamp() > PARTIAL_TTL_MS) return null;
        return b;
    }

    public static ResolvedBuild loadLast(BuildRoot root) {
        return read(dir().resolve("last-" + rootId(root) + ".json"));
    }

    public static void store(BuildRoot root, ResolvedBuild b) {
        String json = GSON.toJson(b);
        write(dir().resolve(b.key() + ".json"), json);
        write(dir().resolve("last-" + rootId(root) + ".json"), json);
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

    private static String rootId(BuildRoot root) {
        return Hashing.of(root.dir().toAbsolutePath().normalize().toString());
    }

    private static ResolvedBuild read(Path f) {
        if (!Files.isRegularFile(f)) return null;
        try {
            ResolvedBuild b = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), ResolvedBuild.class);
            if (b == null || b.artifacts() == null) return null;
            for (Artifact a : b.artifacts()) {
                if (!Files.isRegularFile(Path.of(a.jar()))) return null; // a jar disappeared: list is stale
            }
            return b;
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot read cache entry " + f, e);
            return null;
        }
    }

    private static void write(Path f, String content) {
        try {
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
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
