package dev.jnav.index;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Small cache of open zip files; reads entries with a size limit (jars are untrusted input).
 * A zip is closed after a few idle seconds: on Windows an open jar cannot be replaced, so keeping it
 * open would break {@code mvn install} of a SNAPSHOT the agent is working on. A zip whose file changed
 * on disk is reopened.
 */
final class Zips {
    static final int MAX_ENTRY = 32 * 1024 * 1024;
    private static final int MAX_OPEN = 16;
    static final long IDLE_MS = 10_000;

    private static final class Open {
        final ZipFile zip;
        final long size;
        final long modified;
        long lastUsed;

        Open(ZipFile zip, long size, long modified) {
            this.zip = zip;
            this.size = size;
            this.modified = modified;
        }
    }

    private static final Map<Path, Open> OPEN = new LinkedHashMap<>(MAX_OPEN, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, Open> e) {
            if (size() > MAX_OPEN) {
                closeQuietly(e.getValue().zip);
                return true;
            }
            return false;
        }
    };

    private static ScheduledExecutorService closer;

    private Zips() {}

    /** Entry bytes, or null if the entry is missing. Throws if the entry is larger than the limit. */
    static synchronized byte[] read(Path zip, String entryName) throws IOException {
        ZipFile z = open(zip);
        ZipEntry e = z.getEntry(entryName);
        if (e == null || e.isDirectory()) return null;
        try (InputStream in = z.getInputStream(e)) {
            byte[] b = in.readNBytes(MAX_ENTRY + 1);
            if (b.length > MAX_ENTRY) throw new IOException("entry too large: " + entryName);
            return b;
        }
    }

    private static ZipFile open(Path p) throws IOException {
        BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
        long modified = a.lastModifiedTime().toMillis();
        Open o = OPEN.get(p);
        if (o != null && (o.size != a.size() || o.modified != modified)) {
            OPEN.remove(p);
            closeQuietly(o.zip);
            o = null;
        }
        if (o == null) {
            o = new Open(new ZipFile(p.toFile()), a.size(), modified);
            OPEN.put(p, o);
            startCloser();
        }
        o.lastUsed = System.currentTimeMillis();
        return o.zip;
    }

    /** Closes zips not used for {@link #IDLE_MS}. */
    static void closeIdle() {
        closeIdle(System.currentTimeMillis());
    }

    static synchronized void closeIdle(long now) {
        for (Iterator<Open> it = OPEN.values().iterator(); it.hasNext(); ) {
            Open o = it.next();
            if (now - o.lastUsed >= IDLE_MS) {
                closeQuietly(o.zip);
                it.remove();
            }
        }
    }

    static synchronized int openCount() {
        return OPEN.size();
    }

    private static void startCloser() {
        if (closer != null) return;
        closer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "jnav-zip-closer");
            t.setDaemon(true);
            return t;
        });
        closer.scheduleWithFixedDelay(Zips::closeIdle, IDLE_MS / 2, IDLE_MS / 2, TimeUnit.MILLISECONDS);
    }

    private static void closeQuietly(ZipFile z) {
        try {
            z.close();
        } catch (IOException ignored) {
            // closing a read-only zip
        }
    }
}
