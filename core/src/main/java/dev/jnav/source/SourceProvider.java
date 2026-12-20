package dev.jnav.source;

import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.util.Deadline;
import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Log;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Text of a class: from sources.jar / src.zip if present, otherwise decompiled (cached on disk).
 * Sources of classes compiled from other JVM languages are not shown (only Java is supported).
 */
public final class SourceProvider {
    private static final int MEMORY_CACHE = 64;
    /** Not private: tests empty it, as a new process would start. */
    static final Map<String, SourceText> CACHE = new LinkedHashMap<>(MEMORY_CACHE, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, SourceText> e) {
            return size() > MEMORY_CACHE;
        }
    };

    private SourceProvider() {}

    /** Whether code was found, and if not, whether it is worth asking again soon. */
    public enum Status {
        TEXT,
        /** Being decompiled: the run goes on after this call and stores its result, so a repeated call gets it. */
        DECOMPILING,
        /** The decompiler is busy with other classes: a repeated call may get a turn. */
        BUSY,
        /** No source and no decompilation (unreadable class, decompiler failure). */
        NONE
    }

    public record Found(Status status, SourceText text) {}

    /**
     * A decompilation still running after this long is given up on in answers ("failed", not "repeat the call"):
     * Vineflower ignores interruption, a pathological class could keep a weak model repeating calls forever.
     */
    private static final long GIVE_UP_NANOS = TimeUnit.MINUTES.toNanos(3);

    private record Run(CompletableFuture<SourceText> result, long started) {
        boolean givenUp() {
            return System.nanoTime() - started > GIVE_UP_NANOS;
        }
    }

    /** Decompilations running, by the same key as the caches: one run per class of one jar version. */
    private static final Map<String, Run> RUNNING = new HashMap<>();

    /** Code of the top-level class containing {@code ref}, waiting for a decompilation at most what the call has left. */
    public static Found find(ClassRef ref) {
        ClassRef top = ref.topLevel();
        Container c = top.container();
        String key = c.cacheId() + "|" + top.binaryName();
        synchronized (CACHE) {
            SourceText cached = CACHE.get(key);
            if (cached != null) return new Found(Status.TEXT, cached);
        }
        Found found = load(top, key);
        if (found.text() != null) remember(key, found.text());
        return found;
    }

    private static void remember(String key, SourceText st) {
        synchronized (CACHE) {
            CACHE.put(key, st);
        }
    }

    private static Found load(ClassRef top, String key) {
        Container c = top.container();
        String internal = top.internalName();
        String pkgPath = top.packageName().replace('.', '/');
        String fileName = top.simpleBinary() + ".java";
        try {
            byte[] b = c.readClass(internal);
            if (b == null) return new Found(Status.NONE, null);
            ClassNode n = new ClassNode();
            new ClassReader(b).accept(n, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
            if (n.sourceFile != null) fileName = n.sourceFile;
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot read class " + top.binaryName(), e);
            return new Found(Status.NONE, null);
        }
        String path = pkgPath.isEmpty() ? fileName : pkgPath + "/" + fileName;
        if (fileName.endsWith(".java")) {
            try {
                String text = c.readSource(pkgPath, fileName);
                if (text != null) return new Found(Status.TEXT, new SourceText(text, SourceText.Origin.SOURCE, c.sourceOrigin(), path));
            } catch (IOException e) {
                Log.warn("cannot read source " + path + " of " + c.label(), e);
            }
        }
        return decompiled(top, key);
    }

    private static Found decompiled(ClassRef top, String key) {
        Container c = top.container();
        String javaPath = top.internalName() + ".java";
        Path cacheFile = Dirs.cacheDir().resolve("decompiled")
                .resolve(Hashing.of(c.cacheId(), Decompiler.NAME))
                .resolve(cacheFileName(top.internalName()));
        Duration wait = Deadline.atMost(Duration.ofSeconds(Decompiler.TIMEOUT_SECONDS));
        Run run;
        synchronized (RUNNING) {
            // the map before the file: a run writes the file before it leaves the map
            run = running(key);
            if (run == null) {
                SourceText stored = stored(cacheFile, javaPath);
                if (stored != null) return new Found(Status.TEXT, stored);
            }
        }
        if (run == null) {
            if (!Decompiler.acquire(wait)) {
                // both decompilers on classes given up on: they may never come back, say so instead of "busy"
                return new Found(allGivenUp() ? Status.NONE : Status.BUSY, null);
            }
            synchronized (RUNNING) {
                run = running(key); // started by another call while this one waited for a permit
                SourceText stored = run == null ? stored(cacheFile, javaPath) : null;
                if (run != null || stored != null) {
                    Decompiler.release();
                    if (stored != null) return new Found(Status.TEXT, stored);
                } else {
                    CompletableFuture<SourceText> result =
                            Decompiler.start(c, top.internalName(), text -> store(key, cacheFile, javaPath, text));
                    Run mine = new Run(result, System.nanoTime());
                    run = mine;
                    RUNNING.put(key, mine);
                    result.whenComplete((st, e) -> {
                        synchronized (RUNNING) {
                            RUNNING.remove(key, mine);
                        }
                    });
                }
            }
            wait = Deadline.atMost(Duration.ofSeconds(Decompiler.TIMEOUT_SECONDS)); // waiting for the permit took some
        }
        if (run.givenUp()) return new Found(Status.NONE, null);
        try {
            SourceText st = wait.isZero() ? run.result().getNow(null) : run.result().get(wait.toNanos(), TimeUnit.NANOSECONDS);
            if (st != null) return new Found(Status.TEXT, st);
            return run.result().isDone() ? new Found(Status.NONE, null) : new Found(Status.DECOMPILING, null);
        } catch (TimeoutException e) {
            if (!Deadline.isSet()) {
                // the CLI exits after this answer and the run with it: "repeat the call" would only repeat the wait
                Log.warn("decompilation timed out: " + top.binaryName(), null);
                return new Found(Status.NONE, null);
            }
            Log.info("decompilation goes on after the call: " + top.binaryName());
            return new Found(Status.DECOMPILING, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Found(Status.DECOMPILING, null);
        } catch (ExecutionException e) {
            return new Found(Status.NONE, null);
        }
    }

    /** Longer names would not fit into a file name; the end says more than the package. */
    private static final int MAX_NAME_IN_FILE = 180;

    /**
     * A name for the file of a class. The class name comes from the jar and may be anything, {@code C:\x\Evil} too: as a
     * path it would leave the cache. The hash keeps apart what became equal, and a.Foo and a.FOO on case-insensitive file
     * systems (obfuscated jars).
     */
    static String cacheFileName(String internalName) {
        StringBuilder sb = new StringBuilder();
        for (char c : internalName.replace('/', '.').toCharArray()) {
            sb.append(Character.isLetterOrDigit(c) || "_$.-".indexOf(c) >= 0 ? c : '_');
        }
        String name = sb.substring(Math.max(0, sb.length() - MAX_NAME_IN_FILE));
        return name + "-" + Hashing.of(internalName).substring(0, 8) + ".java";
    }

    /** The run for the key, unless it has completed (its result is then in the caches: it may not have left the map yet). */
    private static Run running(String key) {
        Run r = RUNNING.get(key);
        return r == null || r.result().isDone() ? null : r;
    }

    private static boolean allGivenUp() {
        synchronized (RUNNING) {
            long old = RUNNING.values().stream().filter(r -> !r.result().isDone() && r.givenUp()).count();
            return old >= Decompiler.MAX_RUNNING;
        }
    }

    private static SourceText stored(Path cacheFile, String javaPath) {
        try {
            if (Files.isRegularFile(cacheFile)) {
                return new SourceText(Files.readString(cacheFile, StandardCharsets.UTF_8), SourceText.Origin.DECOMPILED, Decompiler.NAME, javaPath);
            }
        } catch (IOException ignored) {
            // decompile again
        }
        return null;
    }

    /**
     * Runs in the decompiler's thread, also when the caller stopped waiting: the next call finds the text in memory
     * or, from another process, on disk. One run per key in a process, so the temporary file has one writer here;
     * the move makes the file appear whole to other processes.
     */
    private static SourceText store(String key, Path cacheFile, String javaPath, String text) {
        Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
        try {
            Files.createDirectories(cacheFile.getParent());
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Log.warn("cannot cache decompiled " + javaPath, e);
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // left behind; harmless
            }
        }
        SourceText st = new SourceText(text, SourceText.Origin.DECOMPILED, Decompiler.NAME, javaPath);
        remember(key, st);
        return st;
    }
}
