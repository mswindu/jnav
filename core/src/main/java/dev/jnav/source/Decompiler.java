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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.Manifest;

/** Decompiles one top-level class (with its nested classes) to Java with Vineflower. */
public final class Decompiler {
    public static final String NAME = "Vineflower 1.12.0";
    /** Vineflower ignores interruption: a timed-out run keeps its thread until it ends by itself. */
    public static final long TIMEOUT_SECONDS = 20;
    private static final int MAX_STUCK = 2;
    private static final Set<Thread> STUCK = ConcurrentHashMap.newKeySet();
    private static ExecutorService exec = newExec();

    private Decompiler() {}

    private static ExecutorService newExec() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "jnav-decompiler");
            t.setDaemon(true);
            return t;
        });
    }

    /** Java text of the class, or null if decompilation failed. */
    public static synchronized String decompile(Container c, String topInternal) {
        STUCK.removeIf(t -> !t.isAlive());
        if (STUCK.size() >= MAX_STUCK) {
            // earlier runs still busy: do not pile up threads burning CPU
            Log.warn("decompilation skipped, " + STUCK.size() + " earlier runs still busy: " + topInternal, null);
            return null;
        }
        List<String> names = new ArrayList<>();
        names.add(topInternal);
        String prefix = topInternal + "$";
        for (String n : c.classNames()) {
            if (n.startsWith(prefix)) names.add(n);
        }
        Thread[] worker = new Thread[1];
        Future<String> f = exec.submit(() -> {
            worker[0] = Thread.currentThread();
            return run(c, topInternal, names);
        });
        try {
            return f.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            exec.shutdownNow();
            exec = newExec();
            if (worker[0] != null && worker[0].isAlive()) STUCK.add(worker[0]);
            Log.warn("decompilation timed out: " + topInternal, null);
            return null;
        } catch (Exception e) {
            Log.warn("decompilation failed: " + topInternal, e);
            return null;
        }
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
