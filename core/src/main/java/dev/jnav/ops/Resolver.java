package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.JdkApi;
import dev.jnav.util.Text;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Finds classes by forgiving names and members through the type hierarchy. */
public final class Resolver {
    private final ClassIndex ix;
    /** Lowest Java release the project's builds compile for; JDK members newer than it are marked. Null: unknown. */
    private final Integer target;
    /** Release of each build (by name) whose release is known. */
    private final Map<String, Integer> releases;

    public Resolver(ClassIndex ix) {
        this(ix, Map.of());
    }

    /** One build, or builds that all compile for the same release. */
    public Resolver(ClassIndex ix, Integer target) {
        this(ix, target == null ? Map.of() : Map.of("", target));
    }

    public Resolver(ClassIndex ix, Map<String, Integer> releases) {
        this.ix = ix;
        this.releases = releases;
        Integer min = null;
        for (Integer r : releases.values()) if (min == null || r < min) min = r;
        this.target = min;
    }

    /** The class's jar and the builds of this workspace that use it: {@link ClassIndex#where}. */
    public String where(ClassRef ref) {
        return ix.where(ref.container());
    }

    public ClassIndex index() {
        return ix;
    }

    public Integer target() {
        return target;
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

    /** Similar class names for "did you mean". */
    public List<String> fuzzy(String raw, int limit) {
        String q = Text.lastSegment(Text.stripGenerics(raw).replaceAll("\\s+", "")).toLowerCase(Locale.ROOT);
        if (q.length() < 2) return List.of();
        int maxDist = q.length() <= 4 ? 1 : q.length() <= 8 ? 2 : 3;
        List<String[]> scored = new ArrayList<>();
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
            for (String b : ix.bySimpleName(simple)) scored.add(new String[] {b, String.valueOf(score)});
        }
        scored.sort(Comparator.<String[]>comparingInt(s -> Integer.parseInt(s[1]))
                .thenComparingInt(s -> penalty(s[0]))
                .thenComparingInt(s -> s[0].length()));
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String[] s : scored) {
            if (penalty(s[0]) >= 5) continue; // JDK internals and shaded copies are never what the agent wants
            out.add(s[0]);
            if (out.size() >= limit) break;
        }
        return new ArrayList<>(out);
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

    public ClassRef ref(String binaryName) {
        return ix.primary(binaryName);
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

    /**
     * Which builds cannot use an API that appeared in {@code since}: "NOT available in Java 17, which this
     * project compiles for", or, when the builds differ, "NOT available in build a (Java 11); available in
     * build b (Java 17)". Null if every build can use it.
     */
    public String unavailable(Integer since) {
        if (since == null || target == null) return null;
        Map<String, Integer> lacking = new LinkedHashMap<>();
        Map<String, Integer> having = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : releases.entrySet()) (e.getValue() < since ? lacking : having).put(e.getKey(), e.getValue());
        if (lacking.isEmpty()) return null;
        if (having.isEmpty()) {
            Set<Integer> rs = new TreeSet<>(lacking.values());
            if (rs.size() == 1) return "NOT available in Java " + rs.iterator().next() + ", which this project compiles for";
            return "NOT available in Java " + String.join(" or ", rs.stream().map(String::valueOf).toList())
                    + ", which the builds of this project compile for";
        }
        return "NOT available in " + describe(lacking) + "; available in " + describe(having)
                + ". Pass project_dir of the build you are working in to see only its release";
    }

    private static String describe(Map<String, Integer> builds) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Integer> e : builds.entrySet()) parts.add("build " + e.getKey() + " (Java " + e.getValue() + ")");
        return String.join(", ", parts);
    }

    /** Suffix for a signature line, e.g. "   // Java 21+: NOT available in Java 17, which this project compiles for". */
    public String sinceMark(Integer since) {
        String u = unavailable(since);
        return u == null ? "" : "   // Java " + since + "+: " + u;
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
            ClassRef r = ix.preferIn(sup, c.ref.container());
            if (r == null) continue;
            try {
                out.add(ClassModel.read(r));
            } catch (IOException ignored) {
                // unreadable supertype: skip
            }
        }
        return out;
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
