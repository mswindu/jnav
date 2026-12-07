package dev.jnav.index;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Names of all classes of a workspace (L0): JDK first, then dependency jars in classpath order. */
public final class ClassIndex {
    private final List<Container> containers;
    private final Map<String, List<ClassRef>> byName = new HashMap<>();
    private final Map<String, List<String>> bySimpleLower = new HashMap<>();

    private ClassIndex(List<Container> containers) {
        this.containers = containers;
    }

    public static ClassIndex build(List<Container> containers) {
        containers.parallelStream().forEach(Container::classNames);
        ClassIndex ix = new ClassIndex(List.copyOf(containers));
        for (Container c : containers) {
            for (String internal : c.classNames()) {
                if (isAnonymousOrLocal(internal)) continue;
                String bin = internal.replace('/', '.');
                List<ClassRef> refs = ix.byName.get(bin);
                if (refs == null) {
                    refs = new ArrayList<>(1);
                    ix.byName.put(bin, refs);
                    ix.bySimpleLower.computeIfAbsent(simpleLower(bin), k -> new ArrayList<>(1)).add(bin);
                }
                refs.add(new ClassRef(bin, c));
            }
        }
        return ix;
    }

    static boolean isAnonymousOrLocal(String internal) {
        String simple = internal.substring(internal.lastIndexOf('/') + 1);
        String[] parts = simple.split("\\$", -1);
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].isEmpty() || Character.isDigit(parts[i].charAt(0))) return true;
        }
        return false;
    }

    static String simpleLower(String bin) {
        int i = Math.max(bin.lastIndexOf('.'), bin.lastIndexOf('$'));
        return bin.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    public List<Container> containers() {
        return containers;
    }

    public boolean has(String binaryName) {
        return byName.containsKey(binaryName);
    }

    public List<ClassRef> refs(String binaryName) {
        return byName.getOrDefault(binaryName, List.of());
    }

    /** The class as the compiler would see it: first container in classpath order. */
    public ClassRef primary(String binaryName) {
        List<ClassRef> r = byName.get(binaryName);
        return r == null || r.isEmpty() ? null : r.get(0);
    }

    /** Prefer the given container (e.g. a supertype from the same jar), else the primary. */
    public ClassRef preferIn(String binaryName, Container preferred) {
        for (ClassRef r : refs(binaryName)) {
            if (r.container() == preferred) return r;
        }
        return primary(binaryName);
    }

    public List<String> bySimpleName(String simpleLower) {
        return bySimpleLower.getOrDefault(simpleLower, List.of());
    }

    public Set<String> simpleNames() {
        return bySimpleLower.keySet();
    }

    public Collection<String> allNames() {
        return byName.keySet();
    }

    public int size() {
        return byName.size();
    }
}
