package dev.jnav.index;

import dev.jnav.util.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class JarContainer extends Container {
    private static final Map<Path, JarContainer> ALL = new ConcurrentHashMap<>();

    private final Path jar;
    private final String coords;
    private volatile Path sources;
    private volatile boolean sourcesSearched;
    private volatile List<String> classes;
    private volatile List<String> resources;
    private volatile boolean broken;
    /** Size and modification time of the jar when its table of contents was read. */
    private volatile String stamp;

    private JarContainer(Path jar, String coords) {
        this.jar = jar;
        this.coords = coords;
    }

    /** One instance per jar per process, so the table of contents is read once. */
    public static JarContainer of(Path jar, String coords, Path sources) {
        JarContainer c = ALL.computeIfAbsent(jar.toAbsolutePath().normalize(), p -> new JarContainer(p, coords));
        if (sources != null && c.sources == null) c.sources = sources;
        return c;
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
        list();
        return broken;
    }

    @Override
    public List<String> classNames() {
        list();
        return classes;
    }

    @Override
    public List<String> resourceNames() {
        list();
        return resources;
    }

    private void list() {
        if (classes != null) return;
        synchronized (this) {
            if (classes != null) return;
            List<String> c = new ArrayList<>();
            List<String> r = new ArrayList<>();
            stamp = currentStamp();
            broken = false;
            try (ZipFile z = new ZipFile(jar.toFile())) {
                Enumeration<? extends ZipEntry> en = z.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    String n = e.getName();
                    if (n.contains("..") || n.startsWith("/")) continue; // malformed or hostile entry names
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
            resources = r;
            classes = c;
        }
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
     * the next listing reads it again.
     */
    public boolean refreshIfChanged() {
        if (classes == null || currentStamp().equals(stamp)) return false;
        synchronized (this) {
            classes = null;
            resources = null;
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

    private Path findSiblingSources() {
        String name = jar.getFileName().toString();
        if (!name.endsWith(".jar")) return null;
        String want = name.substring(0, name.length() - 4) + "-sources.jar";
        Path same = jar.resolveSibling(want);
        if (Files.isRegularFile(same)) return same;
        Path versionDir = jar.getParent() == null ? null : jar.getParent().getParent();
        if (versionDir == null) return null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(versionDir, Files::isDirectory)) {
            for (Path d : ds) {
                Path c = d.resolve(want);
                if (Files.isRegularFile(c)) return c;
            }
        } catch (IOException | RuntimeException ignored) {
            // no sibling sources
        }
        return null;
    }
}
