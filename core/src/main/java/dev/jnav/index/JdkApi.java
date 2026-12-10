package dev.jnav.index;

import dev.jnav.util.Log;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Public JDK API of each Java release, from {@code lib/ct.sym} of the running JDK: the same data
 * {@code javac --release N} compiles against. Entries are {@code <releases>/<module>/<class>.sig},
 * where {@code <releases>} lists the releases the entry is valid for, one character each
 * ({@code 8}, {@code 9}, {@code A} = 10, ..., {@code P} = 25).
 * <p>
 * Some JDKs (21, for one) have no data for their own release in ct.sym: javac reads that release from
 * the runtime image instead, and so does this class (public and protected members of exported packages).
 */
public final class JdkApi {
    private static volatile JdkApi instance;

    private final ZipFile ct;
    private final int current = Runtime.version().feature();
    private final int oldest;
    /** The running release is not in ct.sym: its API comes from the runtime image. */
    private final boolean currentFromImage;
    /** Exported package (internal form) -> its system module; filled only if {@link #currentFromImage}. */
    private final Map<String, String> exportedPackages = new HashMap<>();
    private volatile FileSystem jrt;
    /** internal class name -> entry names, one per group of releases. */
    private final Map<String, Map<Character, String>> entries = new HashMap<>();
    private final Map<String, Optional<ClassNode>> nodes = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Optional<ClassNode>> e) {
            return size() > 2000;
        }
    });
    private final Map<String, Integer> sinceCache = new ConcurrentHashMap<>();

    private JdkApi(ZipFile ct) {
        this.ct = ct;
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        if (ct != null) {
            Enumeration<? extends ZipEntry> en = ct.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (!n.endsWith(".sig")) continue;
                int s1 = n.indexOf('/');
                int s2 = s1 < 0 ? -1 : n.indexOf('/', s1 + 1);
                if (s2 < 0) continue;
                String releases = n.substring(0, s1);
                String internal = n.substring(s2 + 1, n.length() - 4);
                Map<Character, String> byRelease = entries.computeIfAbsent(internal, k -> new HashMap<>(4));
                for (char c : releases.toCharArray()) {
                    byRelease.put(c, n);
                    min = Math.min(min, release(c));
                    max = Math.max(max, release(c));
                }
            }
        }
        oldest = min == Integer.MAX_VALUE ? current : min;
        currentFromImage = !entries.isEmpty() && max < current;
        if (currentFromImage) {
            for (ModuleReference ref : ModuleFinder.ofSystem().findAll()) {
                ModuleDescriptor d = ref.descriptor();
                for (ModuleDescriptor.Exports e : d.exports()) {
                    if (!e.isQualified()) exportedPackages.put(e.source().replace('.', '/'), d.name());
                }
            }
        }
    }

    public static JdkApi get() {
        if (instance == null) {
            synchronized (JdkApi.class) {
                if (instance == null) {
                    ZipFile z = null;
                    Path p = Path.of(System.getProperty("java.home"), "lib", "ct.sym");
                    try {
                        if (Files.isRegularFile(p)) z = new ZipFile(p.toFile());
                    } catch (IOException e) {
                        Log.warn("cannot read " + p, e);
                    }
                    instance = new JdkApi(z);
                }
            }
        }
        return instance;
    }

    /** False if the JDK has no ct.sym (a JRE or a stripped image): no checks are possible. */
    public boolean available() {
        return ct != null && !entries.isEmpty();
    }

    public int current() {
        return current;
    }

    /** Releases older than ct.sym knows are checked as the oldest one it knows. */
    public int clamp(int release) {
        return Math.max(oldest, Math.min(current, release));
    }

    static char releaseChar(int r) {
        return r < 10 ? (char) ('0' + r) : (char) ('A' + r - 10);
    }

    static int release(char c) {
        return Character.isDigit(c) ? c - '0' : c - 'A' + 10;
    }

    /** True if ct.sym describes the class in some release: false for JDK internals, which have no history. */
    public boolean knows(String internal) {
        return entries.containsKey(internal) || (currentFromImage && imageNode(internal) != null);
    }

    public boolean hasClass(int release, String internal) {
        if (fromImage(release)) return imageNode(internal) != null;
        Map<Character, String> m = entries.get(internal);
        return m != null && m.containsKey(releaseChar(clamp(release)));
    }

    private boolean fromImage(int release) {
        return currentFromImage && clamp(release) == current;
    }

    private ClassNode node(int release, String internal) {
        if (fromImage(release)) return imageNode(internal);
        Map<Character, String> m = entries.get(internal);
        String entry = m == null ? null : m.get(releaseChar(clamp(release)));
        if (entry == null) return null;
        return nodes.computeIfAbsent(entry, e -> {
            try (InputStream in = ct.getInputStream(ct.getEntry(e))) {
                ClassNode n = new ClassNode();
                new ClassReader(in.readAllBytes()).accept(n, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                return Optional.of(n);
            } catch (IOException | RuntimeException ex) {
                Log.warn("cannot read " + e + " from ct.sym", ex);
                return Optional.empty();
            }
        }).orElse(null);
    }

    /**
     * Public API of a class of the running JDK, read from the runtime image like ct.sym describes it:
     * public classes of exported packages, only their public and protected members. Null otherwise.
     */
    private ClassNode imageNode(String internal) {
        int slash = internal.lastIndexOf('/');
        String module = slash < 0 ? null : exportedPackages.get(internal.substring(0, slash));
        if (module == null) return null;
        return nodes.computeIfAbsent("image:" + internal, k -> {
            try {
                Path file = jrt().getPath("/modules", module, internal + ".class");
                if (!Files.isRegularFile(file)) return Optional.empty();
                ClassNode n = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(n, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                if ((n.access & Opcodes.ACC_PUBLIC) == 0) return Optional.empty();
                int api = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED;
                n.methods.removeIf(m -> (m.access & api) == 0);
                n.fields.removeIf(f -> (f.access & api) == 0);
                return Optional.of(n);
            } catch (IOException | RuntimeException ex) {
                Log.warn("cannot read " + internal + " from the runtime image", ex);
                return Optional.empty();
            }
        }).orElse(null);
    }

    private FileSystem jrt() {
        FileSystem fs = jrt;
        if (fs == null) jrt = fs = FileSystems.getFileSystem(URI.create("jrt:/"));
        return fs;
    }

    /** First release at or after {@code from} that has the class, or null. */
    public Integer classSince(String internal, int from) {
        for (int r = clamp(from); r <= current; r++) if (hasClass(r, internal)) return r;
        return null;
    }

    /**
     * True if the method (by name and parameter types) is in the class or its supertypes in this
     * release. Constructors are looked up in the class only.
     */
    public boolean hasMethod(int release, String internal, String name, String desc) {
        String params = desc.substring(0, desc.indexOf(')') + 1);
        if (name.equals("<init>")) {
            ClassNode n = node(release, internal);
            if (n == null) return false;
            for (MethodNode m : n.methods) if (m.name.equals(name) && m.desc.startsWith(params)) return true;
            return false;
        }
        return inHierarchy(release, internal, n -> {
            for (MethodNode m : n.methods) if (m.name.equals(name) && m.desc.startsWith(params)) return true;
            return false;
        });
    }

    public boolean hasField(int release, String internal, String name) {
        return inHierarchy(release, internal, n -> {
            for (FieldNode f : n.fields) if (f.name.equals(name)) return true;
            return false;
        });
    }

    private boolean inHierarchy(int release, String internal, Predicate<ClassNode> test) {
        Deque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.add(internal);
        while (!queue.isEmpty() && seen.size() < 40) {
            String c = queue.poll();
            if (!seen.add(c)) continue;
            ClassNode n = node(release, c);
            if (n == null) continue;
            if (test.test(n)) return true;
            if (n.superName != null) queue.add(n.superName);
            queue.addAll(n.interfaces);
        }
        return false;
    }

    /**
     * Release in which the method of a JDK class appeared, if it is newer than {@code target};
     * null if it exists in {@code target} or ct.sym does not know the class.
     */
    public Integer methodSince(String internal, String name, String desc, int target) {
        if (!available() || !knows(internal) || clamp(target) >= current) return null;
        String key = "m|" + target + "|" + internal + "|" + name + desc;
        Integer cached = sinceCache.get(key);
        if (cached != null) return cached == 0 ? null : cached;
        Integer since = null;
        if (!hasMethod(target, internal, name, desc)) {
            for (int r = clamp(target) + 1; r <= current; r++) {
                if (hasMethod(r, internal, name, desc)) {
                    since = r;
                    break;
                }
            }
            // not found in any release: not public API (ct.sym has no private members), so nothing to say
        }
        sinceCache.put(key, since == null ? 0 : since);
        return since;
    }

    public Integer fieldSince(String internal, String name, int target) {
        if (!available() || !knows(internal) || clamp(target) >= current) return null;
        if (hasField(target, internal, name)) return null;
        for (int r = clamp(target) + 1; r <= current; r++) if (hasField(r, internal, name)) return r;
        return null;
    }

    /** Release in which a JDK class appeared, if newer than {@code target}; null otherwise or for internals. */
    public Integer classSinceAfter(String internal, int target) {
        if (!available() || !knows(internal) || clamp(target) >= current || hasClass(target, internal)) return null;
        return classSince(internal, target + 1);
    }
}
