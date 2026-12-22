package dev.jnav.index;

import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class JarContainer extends Container {
    private record Key(Path jar, String coords) {}

    /**
     * Table of contents of the jar, replaced as a whole when the jar changes on disk: readers take one snapshot and
     * never see a half-reset state. A new snapshot is a new list object, which tells indexes built from the old one
     * that they are out of date ({@link ClassIndex#isCurrent}).
     *
     * @param stamp size and modification time of the jar when it was read
     */
    private record Toc(List<String> classes, List<String> resources, boolean broken, String stamp) {}

    /**
     * Copies of Jackson, Guava and others inside {@code gradleApi()}, more than half of its classes. Nobody may import
     * them, and a search for {@code ObjectMapper} would find them.
     */
    private static final String GRADLE_PRIVATE = "org/gradle/internal/impldep/";

    /**
     * Entries of the folder above the jar's that are searched for its sources. A version in Gradle's cache has a few hash
     * folders; a jar named by file may lie anywhere, and a look into each of the 16,000 folders in {@code %TEMP%} takes seconds.
     */
    private static final int MAX_SIBLINGS = 200;

    private static final Map<Key, JarContainer> ALL = new ConcurrentHashMap<>();

    private final Path jar;
    private final String coords;
    private volatile Path sources;
    private volatile boolean sourcesSearched;
    private volatile Toc toc;

    private JarContainer(Path jar, String coords) {
        this.jar = jar;
        this.coords = coords;
    }

    /**
     * One instance per jar file and coordinates per process, so the table of contents is read once. The same file
     * under other coordinates (a Maven system-scope jar declared differently in two projects) is another instance,
     * so each project sees its own coordinates.
     */
    public static JarContainer of(Path jar, String coords, Path sources) {
        Path p = jar.toAbsolutePath().normalize();
        JarContainer c = ALL.computeIfAbsent(new Key(p, coords), k -> new JarContainer(p, coords));
        c.addSources(sources);
        return c;
    }

    /** Sources jar given by a build, kept if none is known yet. */
    public void addSources(Path sources) {
        if (sources != null && this.sources == null) this.sources = sources;
    }

    public Path jar() {
        return jar;
    }

    @Override
    public String label() {
        return coords;
    }

    @Override
    public boolean isJdk() {
        return false;
    }

    @Override
    public boolean broken() {
        return toc().broken();
    }

    @Override
    public List<String> classNames() {
        return toc().classes();
    }

    @Override
    public List<String> resourceNames() {
        return toc().resources();
    }

    private Toc toc() {
        Toc t = toc;
        if (t != null) return t;
        synchronized (this) {
            if (toc == null) toc = read();
            return toc;
        }
    }

    private Toc read() {
        List<String> c = new ArrayList<>();
        List<String> r = new ArrayList<>();
        String stamp = currentStamp();
        boolean broken = false;
        try (ZipFile z = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String n = e.getName();
                if (n.contains("..") || n.startsWith("/")) continue; // malformed or hostile entry names
                if (n.startsWith(GRADLE_PRIVATE)) continue;
                if (n.endsWith(".class")) {
                    if (n.startsWith("META-INF/") || n.endsWith("module-info.class") || n.endsWith("package-info.class")) continue;
                    c.add(n.substring(0, n.length() - 6));
                } else {
                    r.add(n);
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot read jar " + jar, e);
            broken = true;
        }
        return new Toc(Collections.unmodifiableList(c), Collections.unmodifiableList(r), broken, stamp);
    }

    private String currentStamp() {
        try {
            return Files.size(jar) + "|" + Files.getLastModifiedTime(jar).toMillis();
        } catch (IOException e) {
            return "missing";
        }
    }

    /**
     * True if the jar changed on disk since its classes were listed (a SNAPSHOT rebuilt by the user);
     * the next listing reads it again. True for the first caller only: other indexes built from the old listing
     * learn it from {@link ClassIndex#isCurrent}.
     */
    public boolean refreshIfChanged() {
        Toc t = toc;
        if (t == null || currentStamp().equals(t.stamp())) return false;
        synchronized (this) {
            if (toc != t) return false; // another caller reset it first
            toc = null;
            sourcesSearched = false;
        }
        return true;
    }

    @Override
    public byte[] readClass(String internalName) throws IOException {
        return Zips.read(jar, internalName + ".class");
    }

    @Override
    public String readSource(String packagePath, String fileName) throws IOException {
        Path s = sourcesJar();
        if (s == null) return null;
        byte[] b = Zips.read(s, packagePath.isEmpty() ? fileName : packagePath + "/" + fileName);
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    @Override
    public String sourceOrigin() {
        return sourcesJar() != null ? "sources.jar" : null;
    }

    @Override
    public byte[] readResource(String path) throws IOException {
        return Zips.read(jar, path);
    }

    @Override
    public String cacheId() {
        try {
            return jar + "|" + Files.size(jar) + "|" + Files.getLastModifiedTime(jar).toMillis();
        } catch (IOException e) {
            return jar.toString();
        }
    }

    /** Sources jar from the build tool, or next to the jar (Maven layout), or in a sibling hash dir (Gradle cache). */
    public Path sourcesJar() {
        if (sourcesSearched) return sources;
        synchronized (this) {
            if (!sourcesSearched) {
                if (sources == null || !Files.isRegularFile(sources)) sources = findSiblingSources();
                sourcesSearched = true;
            }
        }
        return sources;
    }

    /** The jar may lie in a project that is not trusted: a link there to another computer is not followed. */
    private Path findSiblingSources() {
        String name = jar.getFileName().toString();
        if (!name.endsWith(".jar")) return null;
        String want = name.substring(0, name.length() - 4) + "-sources.jar";
        Path same = jar.resolveSibling(want);
        if (NetworkPaths.isFile(same)) return same;
        Path versionDir = jar.getParent() == null ? null : jar.getParent().getParent();
        if (versionDir == null) return null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(versionDir)) {
            int looked = 0;
            for (Path d : ds) {
                if (++looked > MAX_SIBLINGS) return null;
                Path c = d.resolve(want);
                if (NetworkPaths.isDirectory(d) && NetworkPaths.isFile(c)) return c;
            }
        } catch (IOException | RuntimeException ignored) {
            // no sibling sources
        }
        return null;
    }
}
