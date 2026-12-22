package dev.jnav.build;

import dev.jnav.util.Dirs;
import dev.jnav.util.Hashing;
import dev.jnav.util.Text;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

/**
 * jnav's Maven core extension ({@code src/maven-ext}, {@code dev.jnav.mavenext.DependencyProbe}): how Maven loads it and
 * what it writes. It resolves the dependencies of every module inside Maven, with no plugin and without building sibling
 * modules, so neither maven-dependency-plugin nor stand-ins for uninstalled modules are needed.
 */
final class MavenProbe {
    static final String OUT_PROPERTY = "jnav.probe.out";
    /** Where the extension's classes and descriptor lie in jnav's jar (compiled there by core/pom.xml). */
    private static final String ROOT = "jnav/maven-ext/";
    private static final String DESCRIPTOR = "META-INF/plexus/components.xml";
    private static final String EXT_CLASS_PATH = "-Dmaven.ext.class.path=";

    private MavenProbe() {}

    /** How far Maven got, as the extension's file shows. */
    enum State {
        /** No file: Maven did not load the extension (or failed before its session started). */
        NOT_LOADED,
        /** Loaded, but Maven failed before the projects were read: the plugin would fail the same way. */
        PROJECTS_UNREAD,
        /** The extension's own code failed inside this Maven. */
        CRASHED,
        DONE
    }

    record Output(State state, String crash) {}

    /**
     * The arguments that load the extension and name its file. An extension the build already loads is kept: Maven
     * reads {@code maven.ext.class.path} from its arguments ({@code mavenArgs}), and only without one there from its
     * JVM options ({@code .mvn/jvm.config}, {@code MAVEN_OPTS}), which jnav's argument would hide.
     */
    static List<String> args(Path jar, Path out, List<String> mavenArgs, List<String> jvmOptions) {
        String own = extClassPath(mavenArgs);
        if (own == null) own = extClassPath(jvmOptions);
        String cp = own == null || own.isBlank() ? jar.toString() : own + File.pathSeparator + jar;
        return List.of(EXT_CLASS_PATH + cp, "-D" + OUT_PROPERTY + "=" + out, "validate");
    }

    /** The last {@code -Dmaven.ext.class.path} among the options (the last one wins in Maven too), or null. */
    private static String extClassPath(List<String> options) {
        String found = null;
        for (int i = 0; i < options.size(); i++) {
            String t = options.get(i);
            if (t.equals("-D") && i + 1 < options.size()) t = "-D" + options.get(i + 1);
            if (t.startsWith(EXT_CLASS_PATH)) found = t.substring(EXT_CLASS_PATH.length());
        }
        return found;
    }

    static Output parse(Path file, Resolution res, List<String> failures) throws IOException {
        if (!Files.isRegularFile(file)) return new Output(State.NOT_LOADED, null);
        return parse(Files.readAllLines(file, StandardCharsets.UTF_8), res, failures);
    }

    /** Reads the file the extension writes; its format is described in {@code DependencyProbe}. */
    static Output parse(List<String> lines, Resolution res, List<String> failures) {
        if (lines.isEmpty() || !lines.get(0).startsWith("probe\t")) return new Output(State.NOT_LOADED, null);
        boolean end = false;
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split("\t", -1);
            switch (f[0]) {
                case "module" -> {
                    if (f.length < 4 || f[1].isEmpty()) continue;
                    Resolution.Module module = res.module(f[1]);
                    module.pom = Path.of(f[2]);
                    int release = GradleResolver.parseRelease(f[3]);
                    if (release > 0) module.javaRelease = release;
                }
                case "dep" -> {
                    if (f.length < 7 || f[6].isEmpty()) continue;
                    String coords = f[1] + ":" + f[2] + ":" + f[4];
                    if (f[3].equals("sources")) res.sources(coords, f[6]);
                    else if (!f[3].equals("javadoc")) res.artifact(coords, f[6], MavenResolver.scopeRank(f[5]), f[5]);
                }
                case "sources" -> {
                    if (f.length >= 5 && !f[4].isEmpty()) res.sources(f[1] + ":" + f[2] + ":" + f[3], f[4]);
                }
                case "error" -> {
                    if (f.length >= 3) failures.add("module " + f[1] + ": " + Text.oneLine(Text.withoutCredentials(f[2]), 300));
                }
                case "crash" -> {
                    return new Output(State.CRASHED, f.length > 1 ? Text.withoutCredentials(f[1]) : "");
                }
                case "end" -> end = true;
                default -> { }
            }
        }
        return new Output(end ? State.DONE : State.PROJECTS_UNREAD, null);
    }

    /** The extension as a jar in jnav's cache. */
    static Path jar() throws IOException {
        return jar(Dirs.cacheDir().resolve("maven-ext"));
    }

    /**
     * The extension as a jar in {@code dir}, named after its content: written once, never over a jar a running Maven
     * may hold open (Windows), and a new jnav version gets its own.
     */
    static Path jar(Path dir) throws IOException {
        Map<String, byte[]> entries = entries();
        Hashing h = new Hashing();
        entries.forEach((name, bytes) -> h.add(name).add(bytes));
        Path jar = dir.resolve("jnav-maven-ext-" + h.hex().substring(0, 16) + ".jar");
        if (Files.isRegularFile(jar)) return jar;
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "jnav-maven-ext", ".tmp");
        try {
            try (OutputStream os = Files.newOutputStream(tmp); JarOutputStream out = new JarOutputStream(os)) {
                for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                    JarEntry je = new JarEntry(e.getKey());
                    je.setTime(0);
                    out.putNextEntry(je);
                    out.write(e.getValue());
                    out.closeEntry();
                }
            }
            try {
                Files.move(tmp, jar, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                // another jnav process wrote the same jar first (and its Maven may hold it open)
                if (!Files.isRegularFile(jar)) throw e;
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        removeOthers(dir, jar);
        return jar;
    }

    /** Jars of other jnav versions not written for a week: another version may still run and use its own. */
    private static final long KEEP_OTHERS_MS = 7 * 24 * 3600_000L;

    /** Old jars of other jnav versions; one a running Maven still holds open (Windows) stays until next time. */
    private static void removeOthers(Path dir, Path keep) {
        long now = System.currentTimeMillis();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                String n = p.getFileName().toString();
                if (p.equals(keep) || !n.startsWith("jnav-maven-ext-") || !n.endsWith(".jar")) continue;
                try {
                    if (now - Files.getLastModifiedTime(p).toMillis() > KEEP_OTHERS_MS) Files.deleteIfExists(p);
                } catch (IOException e) {
                    // in use
                }
            }
        } catch (IOException e) {
            // nothing to clean
        }
    }

    /** Files of the extension by their path in its jar, from jnav's jar or, in tests, from the classes folder. */
    private static Map<String, byte[]> entries() throws IOException {
        URL url = MavenProbe.class.getClassLoader().getResource(ROOT + DESCRIPTOR);
        if (url == null) throw new IOException("jnav's Maven extension is missing from jnav's jar (" + ROOT + ")");
        Map<String, byte[]> out = new TreeMap<>();
        URLConnection c = url.openConnection();
        if (c instanceof JarURLConnection jc) {
            jc.setUseCaches(false);
            try (JarFile jf = jc.getJarFile()) {
                Enumeration<JarEntry> en = jf.entries();
                while (en.hasMoreElements()) {
                    JarEntry e = en.nextElement();
                    if (e.isDirectory() || !e.getName().startsWith(ROOT)) continue;
                    try (InputStream in = jf.getInputStream(e)) {
                        out.put(e.getName().substring(ROOT.length()), in.readAllBytes());
                    }
                }
            }
            return out;
        }
        Path base;
        try {
            base = Path.of(url.toURI()).getParent().getParent().getParent(); // META-INF/plexus/components.xml
        } catch (URISyntaxException | RuntimeException e) {
            throw new IOException("cannot read jnav's Maven extension from " + url, e);
        }
        try (Stream<Path> s = Files.walk(base)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                out.put(base.relativize(p).toString().replace(File.separatorChar, '/'), Files.readAllBytes(p));
            }
        }
        return out;
    }
}
