package dev.jnav.index;

import dev.jnav.build.Artifact;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Names of all classes of a workspace (L0): JDK first, then dependency jars in classpath order; and which builds of
 * the workspace use each jar. Not changed after it is built (returned lists must not be modified either): a workspace
 * builds a new index when its builds change. Workspaces with the same jars and builds share one: agents pass the module
 * directories of a build as project_dir, and an index takes tens of megabytes.
 */
public final class ClassIndex {
    /** Builds named in full in an answer; the rest are counted. */
    private static final int MAX_BUILD_NAMES = 6;

    /** The indexes in use. */
    private static final List<WeakReference<ClassIndex>> SHARED = new ArrayList<>();

    private final List<Container> containers;
    private final Map<Container, List<Container.Use>> uses;
    /** The class list each container gave when this index was built, to notice a jar re-read since then. */
    private final Map<Container, List<String>> listed;
    private final Map<Container, Set<String>> leftOut;
    private final Map<String, List<ClassRef>> byName = new HashMap<>();
    private final Map<String, List<String>> bySimpleLower = new HashMap<>();

    private ClassIndex(List<Container> containers, Map<Container, List<Container.Use>> uses,
                       Map<Container, List<String>> listed, Map<Container, Set<String>> leftOut) {
        this.containers = containers;
        this.uses = uses;
        this.listed = listed;
        this.leftOut = leftOut;
    }

    /**
     * @param uses builds of this workspace that use each container; a build listed twice for a container counts
     *             with its best rank
     */
    public static ClassIndex build(List<Container> containers, Map<Container, List<Container.Use>> uses) {
        return build(containers, uses, Map.of());
    }

    /** @param leftOut classes (internal names) of a container that are not to be found in it */
    public static ClassIndex build(List<Container> containers, Map<Container, List<Container.Use>> uses,
                                   Map<Container, Set<String>> leftOut) {
        // One call per container: a second one could already see a jar re-read by another workspace.
        Map<Container, List<String>> listed = new ConcurrentHashMap<>();
        containers.parallelStream().forEach(c -> listed.put(c, c.classNames()));
        Map<Container, List<Container.Use>> byContainer = new HashMap<>();
        uses.forEach((c, us) -> byContainer.put(c, bestPerBuild(us)));
        ClassIndex shared = shared(containers, byContainer, listed, leftOut);
        if (shared != null) return shared;
        ClassIndex ix = new ClassIndex(List.copyOf(containers), Map.copyOf(byContainer), Map.copyOf(listed), Map.copyOf(leftOut));
        for (Container c : containers) {
            Set<String> skip = leftOut.getOrDefault(c, Set.of());
            for (String internal : listed.get(c)) {
                if (isAnonymousOrLocal(internal) || skip.contains(internal)) continue;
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
        synchronized (SHARED) {
            // built without the lock, other workspaces must not wait for it: an equal one may be there by now
            ClassIndex same = shared(containers, byContainer, listed, leftOut);
            if (same != null) return same;
            SHARED.add(new WeakReference<>(ix));
            return ix;
        }
    }

    /** The index built before from the same class lists for the same builds, or null. */
    private static ClassIndex shared(List<Container> containers, Map<Container, List<Container.Use>> uses,
                                     Map<Container, List<String>> listed, Map<Container, Set<String>> leftOut) {
        synchronized (SHARED) {
            for (Iterator<WeakReference<ClassIndex>> it = SHARED.iterator(); it.hasNext(); ) {
                ClassIndex ix = it.next().get();
                if (ix == null) it.remove();
                // by reference: a jar that was re-read has a new list, see isCurrent
                else if (ix.containers.equals(containers) && ix.uses.equals(uses) && ix.leftOut.equals(leftOut)
                        && containers.stream().allMatch(c -> ix.listed.get(c) == listed.get(c))) return ix;
            }
            return null;
        }
    }

    /** One use per build directory, the one with the best rank; sorted by build name. */
    private static List<Container.Use> bestPerBuild(List<Container.Use> us) {
        Map<String, Container.Use> best = new HashMap<>();
        for (Container.Use u : us) best.merge(u.dir(), u, (a, b) -> b.rank() < a.rank() ? b : a);
        return best.values().stream().sorted(Comparator.comparing(Container.Use::build)).toList();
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

    /**
     * False if the container's classes were re-read since this index was built: a jar changed on disk, noticed by
     * this or another workspace of the process ({@link JarContainer#refreshIfChanged} is true for one caller only).
     * A container gives the same list object until it is re-read. A container not in this index is current.
     */
    public boolean isCurrent(Container c) {
        List<String> l = listed.get(c);
        return l == null || c.classNames() == l;
    }

    /** Builds of this workspace that use the container, sorted by build name; none for the JDK. */
    public List<Container.Use> uses(Container c) {
        return uses.getOrDefault(c, List.of());
    }

    /**
     * The container and the builds that use it, with a note where it is not on the compile classpath of main code:
     * {@code g:a:1 (build: a, b) [test classpath only: ...]} when all builds agree, else per build:
     * {@code g:a:1 (build: a, b) [in a: test classpath only: ...]}.
     */
    public String where(Container c) {
        List<Container.Use> us = uses(c);
        if (us.isEmpty()) return c.label();
        Map<String, List<String>> buildsByNote = new LinkedHashMap<>();
        boolean someOnMain = false;
        for (Container.Use u : us) {
            String note = Artifact.scopeNote(u.rank(), u.scope());
            if (note == null) someOnMain = true;
            else buildsByNote.computeIfAbsent(note, k -> new ArrayList<>()).add(u.build());
        }
        StringBuilder sb = new StringBuilder(c.label()).append(" (build: ")
                .append(names(us.stream().map(Container.Use::build).toList())).append(')');
        if (buildsByNote.isEmpty()) return sb.toString();
        if (!someOnMain && buildsByNote.size() == 1) {
            return sb.append(" [").append(buildsByNote.keySet().iterator().next()).append(']').toString();
        }
        List<String> parts = new ArrayList<>();
        buildsByNote.forEach((note, builds) -> parts.add("in " + names(builds) + ": " + note));
        return sb.append(" [").append(String.join("; ", parts)).append(']').toString();
    }

    private static String names(List<String> builds) {
        if (builds.size() <= MAX_BUILD_NAMES) return String.join(", ", builds);
        return String.join(", ", builds.subList(0, MAX_BUILD_NAMES)) + " +" + (builds.size() - MAX_BUILD_NAMES) + " more";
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
