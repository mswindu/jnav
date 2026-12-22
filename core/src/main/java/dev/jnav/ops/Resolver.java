package dev.jnav.ops;

import dev.jnav.build.Artifact;
import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.index.JdkApi;
import dev.jnav.util.Text;
import dev.jnav.workspace.Modules;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Finds classes by forgiving names and members through the type hierarchy. */
public final class Resolver {
    private final ClassIndex ix;
    /** Those the answer is for: they decide which version of a library is meant and which JDK members are marked as too new. */
    private final Modules modules;
    /** Lowest Java release these modules compile for; JDK members newer than it are marked. Null: unknown. */
    private final Integer target;

    /** Of a library, the version to take wherever it fits; null: the one that the modules use. */
    private final Container wanted;
    /** How many of the modules use a container: asked for each class of a package. */
    private final Map<Container, Integer> users = new HashMap<>();

    public Resolver(ClassIndex ix) {
        this(ix, Modules.NONE);
    }

    public Resolver(ClassIndex ix, Modules modules) {
        this(ix, modules, null);
    }

    private Resolver(ClassIndex ix, Modules modules, Container wanted) {
        this.ix = ix;
        this.modules = modules;
        this.target = modules.lowestRelease();
        this.wanted = wanted;
    }

    /** For this version of a library, and the modules that use it: among those of this answer if possible. */
    Resolver with(Container version) {
        return new Resolver(ix, modules.usersOf(ix.uses(version)), version);
    }

    /** The class's jar and the builds of this workspace that use it, see {@link ClassIndex#where}. */
    public String where(ClassRef ref) {
        return ix.where(ref.container()) + LibraryVersions.missingInUsedVersion(this, ref);
    }

    Modules modules() {
        return modules;
    }

    public ClassIndex index() {
        return ix;
    }

    /** Binary names matching the query, also ignoring case; best first. Empty if none. */
    public List<String> findClasses(String raw) {
        return findClasses(raw, true);
    }

    /**
     * Binary names matching the query exactly, by nested form or by suffix; best first. Empty if none.
     * With {@code ignoreCase}, also names that differ only in case ({@code restclient}); callers try the
     * exact pass for every reading of a query first, so {@code RestClient.builder} is the method
     * {@code builder()}, not the nested type {@code RestClient.Builder}.
     */
    public List<String> findClasses(String raw, boolean ignoreCase) {
        String q = Text.stripGenerics(raw).replace('/', '.').replaceAll("\\s+", "");
        while (q.endsWith("[]")) q = q.substring(0, q.length() - 2);
        if (q.isEmpty()) return List.of();
        if (ix.has(q)) return List.of(q);
        // "Outer$Inner" without a package: classes are indexed by their last simple name, so match it as "Outer.Inner"
        q = q.replace('$', '.');
        String[] parts = q.split("\\.");
        if (parts.length == 0) return List.of(); // only dots: ".", "$", "$$"
        for (int k = 1; k < parts.length; k++) {
            String cand = String.join(".", Arrays.copyOfRange(parts, 0, parts.length - k))
                    + "$" + String.join("$", Arrays.copyOfRange(parts, parts.length - k, parts.length));
            if (ix.has(cand)) return List.of(cand);
        }
        String last = parts[parts.length - 1];
        List<String> sameSimple = ix.bySimpleName(last.toLowerCase(Locale.ROOT));
        final String fq = q;
        List<String> exact = new ArrayList<>();
        for (String b : sameSimple) {
            String d = b.replace('$', '.');
            if (d.equals(fq) || d.endsWith("." + fq)) exact.add(b);
        }
        if (!exact.isEmpty() || !ignoreCase) return ranked(exact);
        String lq = q.toLowerCase(Locale.ROOT);
        List<String> ci = new ArrayList<>();
        for (String b : sameSimple) {
            String d = b.replace('$', '.').toLowerCase(Locale.ROOT);
            if (d.equals(lq) || d.endsWith("." + lq)) ci.add(b);
        }
        return ranked(ci);
    }

    /** @param distance from the name asked for, less is better */
    private record Similar(String name, int distance, int penalty) {}

    /** Similar class names for "did you mean". */
    public List<String> fuzzy(String raw, int limit) {
        String q = Text.lastSegment(Text.stripGenerics(raw).replaceAll("\\s+", "")).toLowerCase(Locale.ROOT);
        if (q.length() < 2) return List.of();
        int maxDist = q.length() <= 4 ? 1 : q.length() <= 8 ? 2 : 3;
        List<Similar> similar = new ArrayList<>();
        for (String simple : ix.simpleNames()) {
            int lenDiff = Math.abs(simple.length() - q.length());
            // "Mapper" -> ObjectMapper; "ObjectMappers" -> ObjectMapper, but not "ObjectMapper" -> Object
            boolean contains = simple.contains(q)
                    || (q.length() >= 5 && q.contains(simple) && simple.length() >= 4 && simple.length() * 3 >= q.length() * 2);
            int dist = lenDiff <= maxDist ? Text.levenshtein(simple, q) : Integer.MAX_VALUE;
            int score;
            if (contains) score = Math.min(dist, 3 + lenDiff / 3); // partial name: "Mapper" -> ObjectMapper
            else if (dist <= maxDist) score = dist;                // typo: "ObjectMaper" -> ObjectMapper
            else continue;
            for (String b : ix.bySimpleName(simple)) {
                int penalty = penalty(b);
                if (penalty < 5) similar.add(new Similar(b, score, penalty)); // JDK internals and shaded copies are never what the agent wants
            }
        }
        similar.sort(Comparator.comparingInt(Similar::distance)
                .thenComparingInt(Similar::penalty)
                .thenComparingInt(s -> s.name().length()));
        return similar.stream().limit(limit).map(Similar::name).toList();
    }

    private List<String> ranked(List<String> names) {
        List<String> out = new ArrayList<>(names);
        out.sort(Comparator.comparingInt(Resolver::penalty).thenComparingInt(String::length).thenComparing(s -> s));
        return out;
    }

    /** Lower is better: public JDK API first, internal and shaded packages last. */
    static int penalty(String bin) {
        int p = 0;
        if (bin.startsWith("java.") || bin.startsWith("javax.")) p -= 2;
        // desktop UI: java.awt.List must not win over java.util.List
        if (bin.startsWith("java.awt.") || bin.startsWith("javax.swing.") || bin.startsWith("java.applet.")) p += 3;
        if (bin.contains(".internal.") || bin.contains(".impl.")) p += 5;
        if (bin.startsWith("sun.") || bin.startsWith("com.sun.") || bin.startsWith("jdk.internal.")) p += 8;
        if (bin.contains("shaded") || bin.contains(".repackaged.") || bin.contains(".thirdparty.")) p += 6;
        if (bin.contains("$")) p += 1;
        return p;
    }

    /** The class in the version that the modules of the answer use; null if no container has it. */
    public ClassRef ref(String binaryName) {
        List<ClassRef> refs = ix.refs(binaryName);
        if (refs.size() < 2) return refs.isEmpty() ? null : refs.get(0);
        Container best = preferred(refs.stream().map(ClassRef::container).toList());
        for (ClassRef r : refs) if (r.container() == best) return r;
        return refs.get(0);
    }

    /** Of jars with the same class, or of versions of one library, in the order of the index. */
    Container preferred(List<Container> containers) {
        Container first = containers.get(0); // the compiler takes this one, unless the module has another version of it
        String library = Artifact.library(first.label());
        if (first.isJdk() || library == null) return first;
        if (wanted != null && containers.contains(wanted)) return wanted;
        return Collections.min(containers, Comparator
                .comparing((Container c) -> users(c) == 0)
                .thenComparing(c -> !library.equals(Artifact.library(c.label())))
                .thenComparing(c -> ix.uses(c).stream().mapToInt(Container.Use::rank).min().orElse(Artifact.OTHER))
                .thenComparing(c -> -users(c)));
    }

    private int users(Container c) {
        return users.computeIfAbsent(c, k -> modules.users(ix.uses(k)));
    }

    /** A method with the class that declares it (a supertype for inherited methods). */
    public record Method(ClassModel owner, MethodNode node) {
        public List<String> erased() {
            return owner.erasedParams(node);
        }

        public String signature() {
            return owner.methodSignature(node);
        }
    }

    /**
     * @param declaring the class where the name was found first (the field's class for a field)
     * @param methods   all overloads visible through the class: its own and inherited ones, subclass first
     */
    public record MemberMatch(ClassModel declaring, List<Method> methods, FieldNode field, boolean ctor) {}

    public MemberMatch findMember(ClassRef ref, String name) throws IOException {
        ClassModel cm = ClassModel.read(ref);
        if (name.equals("<init>") || name.equals(ref.simpleName())) {
            List<Method> cs = new ArrayList<>();
            for (MethodNode m : cm.methodsNamed("<init>")) cs.add(new Method(cm, m));
            return cs.isEmpty() ? null : new MemberMatch(cm, cs, null, true);
        }
        // All overloads with this name in the whole hierarchy: BufferedWriter.write must also show
        // Writer.write(String), JpaRepository.findAll must also show findAll(Pageable).
        Deque<ClassModel> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        Set<String> descriptors = new HashSet<>();
        List<Method> methods = new ArrayList<>();
        ClassModel firstOwner = null;
        ClassModel fieldOwner = null;
        FieldNode field = null;
        queue.add(cm);
        seen.add(ref.binaryName());
        while (!queue.isEmpty() && seen.size() <= 60) {
            ClassModel c = queue.poll();
            for (MethodNode m : c.methodsNamed(name)) {
                boolean inherited = c != cm;
                if (inherited && (m.access & Opcodes.ACC_PRIVATE) != 0) continue; // private methods are not inherited
                if (inherited && (m.access & Opcodes.ACC_STATIC) != 0 && c.isInterface()) continue; // nor interface statics
                String params = m.desc.substring(0, m.desc.indexOf(')') + 1);
                if (!descriptors.add(params)) continue; // overridden in a subclass: keep the subclass version
                methods.add(new Method(c, m));
                if (firstOwner == null) firstOwner = c;
            }
            if (field == null) {
                FieldNode f = c.field(name);
                if (f != null && (c == cm || (f.access & Opcodes.ACC_PRIVATE) == 0)) {
                    field = f;
                    fieldOwner = c;
                }
            }
            queue.addAll(supertypes(c, seen));
        }
        if (!methods.isEmpty()) return new MemberMatch(firstOwner, methods, null, false);
        if (field != null) return new MemberMatch(fieldOwner, List.of(), field, false);
        return null;
    }

    // ---- JDK release of the project ----

    /** JDK release where a member newer than the project's target appeared, or null. */
    public Integer since(ClassModel owner, MethodNode m) {
        if (target == null || !owner.ref.container().isJdk()) return null;
        return JdkApi.get().methodSince(owner.ref.internalName(), m.name, m.desc, target);
    }

    public Integer since(ClassModel owner, FieldNode f) {
        if (target == null || !owner.ref.container().isJdk()) return null;
        return JdkApi.get().fieldSince(owner.ref.internalName(), f.name, target);
    }

    public Integer since(ClassRef ref) {
        if (target == null || !ref.container().isJdk()) return null;
        return JdkApi.get().classSinceAfter(ref.internalName(), target);
    }

    /** Which modules cannot use an API that appeared in {@code since}, see {@link Modules#lacking}. Null if all can. */
    public String unavailable(Integer since) {
        return modules.lacking(since);
    }

    /** Suffix for a signature line, e.g. "   // Java 21+: NOT available in Java 17, which this project compiles for". */
    public String sinceMark(Integer since) {
        String lacking = modules.lackingShort(since);
        return lacking == null ? "" : "   // Java " + since + "+: " + lacking;
    }

    /** Lowest release a class of the JDK package exists in after the target, if no class of it exists in the target. */
    public Integer packageSince(String pkg) {
        if (target == null) return null;
        String prefix = pkg + ".";
        Integer since = null;
        for (String n : ix.allNames()) {
            if (!n.startsWith(prefix) || n.indexOf('.', prefix.length()) >= 0) continue;
            ClassRef r = ix.primary(n);
            if (r == null || !r.container().isJdk() || !JdkApi.get().knows(r.internalName())) continue;
            Integer s = since(r);
            if (s == null) return null; // some class of the package is available
            if (since == null || s < since) since = s;
        }
        return since;
    }

    public String methodLine(ClassModel owner, MethodNode m) {
        return owner.methodSignature(m) + sinceMark(since(owner, m));
    }

    public String methodLine(Method m) {
        return methodLine(m.owner(), m.node());
    }

    public String fieldLine(ClassModel owner, FieldNode f) {
        return owner.fieldSignature(f) + sinceMark(since(owner, f));
    }

    /** Direct supertypes that can be found on the classpath. */
    public List<ClassModel> supertypes(ClassModel c, Set<String> seen) {
        List<ClassModel> out = new ArrayList<>();
        for (String sup : c.supertypes()) {
            if (!seen.add(sup)) continue;
            ClassRef r = supertype(sup, c.ref.container());
            if (r == null) continue;
            try {
                out.add(ClassModel.read(r));
            } catch (IOException ignored) {
                // unreadable supertype: skip
            }
        }
        return out;
    }

    /** From the same jar, else as the modules that use this jar see it. */
    private ClassRef supertype(String binaryName, Container jar) {
        List<ClassRef> refs = ix.refs(binaryName);
        for (ClassRef r : refs) if (r.container() == jar) return r;
        if (refs.size() < 2) return ref(binaryName);
        Modules here = modules.usersOf(ix.uses(jar));
        return (here == modules ? this : new Resolver(ix, here, wanted)).ref(binaryName);
    }

    /** All classes in the hierarchy (the class first), for member suggestions. */
    public List<ClassModel> hierarchy(ClassModel cm, int max) {
        List<ClassModel> out = new ArrayList<>();
        Deque<ClassModel> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        seen.add(cm.ref.binaryName());
        queue.add(cm);
        while (!queue.isEmpty() && out.size() < max) {
            ClassModel c = queue.poll();
            out.add(c);
            queue.addAll(supertypes(c, seen));
        }
        return out;
    }

    /**
     * Public and protected methods that the class gets from its library supertypes, each once, in its most specific
     * version. Methods declared in the JDK (those of Throwable, Map, ...) are left out: they are well known and would
     * hide the few that matter.
     */
    public List<Method> inheritedMethods(ClassModel cm) {
        List<Method> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ClassModel c : hierarchy(cm, 60)) {
            if (c.ref.container().isJdk()) continue;
            for (MethodNode m : c.methods(false)) {
                if (ClassModel.isConstructor(m)) continue;
                if (c != cm && c.isInterface() && (m.access & Opcodes.ACC_STATIC) != 0) continue; // not inherited
                boolean first = seen.add(m.name + m.desc.substring(0, m.desc.indexOf(')') + 1));
                if (first && c != cm) out.add(new Method(c, m));
            }
        }
        return out;
    }

    /** Overloads whose erased simple parameter types match the query; all overloads if params is null. */
    public static List<Method> filterByParams(List<Method> ms, List<String> params) {
        if (params == null) return ms;
        List<Method> out = new ArrayList<>();
        for (Method m : ms) {
            List<String> erased = m.erased();
            if (erased.size() != params.size()) continue;
            boolean ok = true;
            for (int i = 0; i < erased.size() && ok; i++) {
                String q = params.get(i);
                String e = erased.get(i);
                ok = q.equalsIgnoreCase(e) || (looksLikeTypeVariable(q) && e.replace("[]", "").equals("Object")
                        && q.endsWith("[]") == e.endsWith("[]"));
            }
            if (ok) out.add(m);
        }
        return out;
    }

    static boolean looksLikeTypeVariable(String s) {
        String b = s.replace("[]", "");
        return b.length() <= 2 && !b.isEmpty() && Character.isUpperCase(b.charAt(0));
    }
}
