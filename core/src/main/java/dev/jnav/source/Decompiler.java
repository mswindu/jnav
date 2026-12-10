package dev.jnav.source;

import dev.jnav.index.Container;
import dev.jnav.util.Log;
import org.jetbrains.java.decompiler.main.decompiler.BaseDecompiler;
import org.jetbrains.java.decompiler.main.extern.IContextSource;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.jar.Manifest;

/** Decompiles one top-level class (with its nested classes) to Java with Vineflower. */
public final class Decompiler {
    public static final String NAME = "Vineflower 1.12.0";
    /** Longest wait for one decompilation; within an MCP call, at most what is left of its budget. */
    public static final long TIMEOUT_SECONDS = 20;
    /**
     * Decompilations at the same time. Vineflower ignores interruption: a run that outlives its caller keeps its
     * permit until it ends by itself, so at most this many threads ever burn CPU on it.
     */
    static final int MAX_RUNNING = 2;
    private static final Semaphore PERMITS = new Semaphore(MAX_RUNNING);

    /** Turns classes into Java text (tests replace Vineflower). */
    interface Engine {
        String decompile(Container c, String topInternal, List<String> names);
    }

    static final Engine VINEFLOWER = Decompiler::run;
    static volatile Engine engine = VINEFLOWER;

    private Decompiler() {}

    /** Waits up to {@code wait} for a free decompiler; true: the caller holds a permit and must {@link #start} or {@link #release}. */
    static boolean acquire(Duration wait) {
        try {
            return wait.isZero() ? PERMITS.tryAcquire() : PERMITS.tryAcquire(wait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static void release() {
        PERMITS.release();
    }

    static int freePermits() {
        return PERMITS.availablePermits();
    }

    /**
     * Decompiles the top-level class (with its nested classes) on a thread of its own, with a permit from
     * {@link #acquire} that is released when the run ends. {@code done} turns the text into the result in that thread,
     * before the future completes (a late result is stored even if nobody waits any more). The future completes with
     * null if decompilation failed, whatever it threw.
     */
    static <T> CompletableFuture<T> start(Container c, String topInternal, Function<String, T> done) {
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            Thread t = new Thread(() -> {
                try {
                    // listed here, not by the caller: a jar re-read after a change takes a while, and callers hold a lock
                    List<String> names = new ArrayList<>();
                    names.add(topInternal);
                    String prefix = topInternal + "$";
                    for (String n : c.classNames()) {
                        if (n.startsWith(prefix)) names.add(n);
                    }
                    String text = engine.decompile(c, topInternal, names);
                    result.complete(text == null ? null : done.apply(text));
                } catch (Throwable e) { // Vineflower can fail with errors too (StackOverflowError on deep code)
                    Log.warn("decompilation failed: " + topInternal, e);
                    result.complete(null);
                } finally {
                    PERMITS.release();
                }
            }, "jnav-decompiler");
            t.setDaemon(true);
            t.start();
        } catch (Throwable e) { // no thread: its permit would never come back
            PERMITS.release();
            Log.warn("cannot start a decompilation: " + topInternal, e);
            result.complete(null);
        }
        return result;
    }

    private static String run(Container c, String topInternal, List<String> names) {
        Map<String, String> out = new HashMap<>();
        IContextSource source = new IContextSource() {
            @Override
            public String getName() {
                return "jnav:" + topInternal;
            }

            @Override
            public Entries getEntries() {
                List<Entry> classes = new ArrayList<>();
                for (String n : names) classes.add(Entry.atBase(n));
                return new Entries(classes, List.of(), List.of());
            }

            @Override
            public InputStream getInputStream(String resource) throws IOException {
                String n = resource.endsWith(CLASS_SUFFIX) ? resource.substring(0, resource.length() - CLASS_SUFFIX.length()) : resource;
                byte[] b = c.readClass(n);
                if (b == null) throw new IOException("missing class " + n);
                return new ByteArrayInputStream(b);
            }

            @Override
            public IOutputSink createOutputSink(IResultSaver saver) {
                return new IOutputSink() {
                    @Override
                    public void begin() {}

                    @Override
                    public void acceptClass(String qualifiedName, String fileName, String content, int[] mapping) {
                        if (content != null) out.put(qualifiedName, content);
                    }

                    @Override
                    public void acceptDirectory(String directory) {}

                    @Override
                    public void acceptOther(String path) {}

                    @Override
                    public void close() {}
                };
            }
        };

        Map<String, Object> options = new HashMap<>();
        options.put(IFernflowerPreferences.DECOMPILE_GENERIC_SIGNATURES, "1");
        options.put(IFernflowerPreferences.REMOVE_SYNTHETIC, "1");
        options.put(IFernflowerPreferences.REMOVE_BRIDGE, "1");
        options.put(IFernflowerPreferences.INDENT_STRING, "    ");
        options.put(IFernflowerPreferences.NEW_LINE_SEPARATOR, "1");
        options.put(IFernflowerPreferences.MAX_PROCESSING_METHOD, "10");
        options.put(IFernflowerPreferences.THREADS, "1");
        options.put(IFernflowerPreferences.LOG_LEVEL, "error");
        options.put("kt-enable", "0"); // Java output only, also for classes compiled from Kotlin

        BaseDecompiler d = new BaseDecompiler(NO_SAVER, options, IFernflowerLogger.NO_OP);
        d.addSource(source);
        d.decompileContext();
        String text = out.get(topInternal);
        if (text == null && !out.isEmpty()) text = out.values().iterator().next();
        return text;
    }

    private static final IResultSaver NO_SAVER = new IResultSaver() {
        @Override
        public void saveFolder(String path) {}

        @Override
        public void copyFile(String source, String path, String entryName) {}

        @Override
        public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) {}

        @Override
        public void createArchive(String path, String archiveName, Manifest manifest) {}

        @Override
        public void saveDirEntry(String path, String archiveName, String entryName) {}

        @Override
        public void copyEntry(String source, String path, String archiveName, String entry) {}

        @Override
        public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) {}

        @Override
        public void closeArchive(String path, String archiveName) {}
    };
}
