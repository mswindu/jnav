package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.source.MemberExtractor;
import dev.jnav.source.SourceProvider;
import dev.jnav.source.SourceText;
import dev.jnav.util.Text;
import dev.jnav.workspace.Workspace;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** {@code java_lookup}: class outline or member code in one call, from a forgiving query. */
public final class Lookup {
    static final int MAX_CHARS = 20_000;
    static final int MAX_CODE_CHARS = 12_000;
    /** With more overloads than this the answer is their list, without code. */
    static final int MAX_OVERLOADS_WITH_CODE = 5;
    /** Lines of overloads next to something else. */
    private static final int MAX_OTHER_OVERLOADS = 15;

    private Lookup() {}

    public static String run(ClassIndex ix, Workspace ws, String query, boolean all, Style st) {
        List<Query> qs = Query.interpretations(query);
        if (qs.isEmpty()) {
            return "Empty query. Examples: " + st.lookup("RestClient") + ", " + st.lookup("RestClient.Builder.baseUrl");
        }
        Resolver rs = new Resolver(ix, ws.javaReleases());
        String note = ws.incompleteNote();
        if (LibraryOutline.isCoordinates(query)) return cap(withNote(LibraryOutline.run(ix, query, note, st), note));
        // Exact case for every reading first: "RestClient.builder" is the method builder(), not RestClient.Builder.
        String found = tryInterpretations(rs, ws, qs, all, st, false);
        // a dotted package name before names in another case: "io.netty" is not a member of java.lang.IO
        if (found == null && query.contains(".")) found = LibraryOutline.run(ix, query, note, st);
        if (found == null) found = tryInterpretations(rs, ws, qs, all, st, true);
        if (found != null) return cap(withNote(found, note));
        String redirect = projectRedirect(ws, qs);
        if (redirect != null) return redirect;
        String library = LibraryOutline.run(ix, query, note, st);
        return cap(withNote(library != null ? library : notFound(rs, query, qs, note), note));
    }

    private static String tryInterpretations(Resolver rs, Workspace ws, List<Query> qs, boolean all, Style st, boolean ignoreCase) {
        for (Query q : qs) {
            List<String> classes = rs.findClasses(q.classPart(), ignoreCase);
            if (classes.isEmpty()) continue;
            String body;
            try {
                if (q.member() == null) {
                    if (classes.size() == 1) {
                        body = outline(rs, rs.ref(classes.get(0)), all, st);
                    } else if (clearlyBest(classes)) {
                        body = outline(rs, rs.ref(classes.get(0)), all, st) + otherClasses(rs, q.classPart(), classes.subList(1, classes.size()), st);
                    } else {
                        body = classList(rs, q.classPart(), classes, st);
                    }
                } else {
                    body = memberQuery(rs, q, classes, st);
                }
            } catch (IOException e) {
                body = "Cannot read the class: " + e.getMessage();
            }
            List<String> own = ws.projectClasses().find(q.classPart());
            if (!own.isEmpty()) body += "\nThe project itself also has a class with this name: " + projectFiles(ws, own);
            return body;
        }
        return null;
    }

    /** Hard limit for any answer: a weak model must never get a flood of text. */
    public static final int HARD_LIMIT = 24_000;

    public static String cap(String text) {
        if (text == null || text.length() <= HARD_LIMIT) return text;
        int cut = text.lastIndexOf('\n', HARD_LIMIT - 200);
        if (cut < HARD_LIMIT / 2) cut = HARD_LIMIT - 200;
        return text.substring(0, cut) + "\n... answer cut at " + HARD_LIMIT + " characters. Ask for less: one method with "
                + "parameter types, or java_source with from_line/to_line.\n";
    }

    /** Answer for a class of the project itself: where its source file is. Null if no project class matches. */
    static String projectRedirect(Workspace ws, List<Query> qs) {
        for (Query q : qs) {
            List<String> own = ws.projectClasses().find(q.classPart());
            if (own.isEmpty()) continue;
            String what = q.member() == null ? "'" + q.classPart() + "'" : "'" + q.classPart() + "' (asked for '" + q.member() + "')";
            return what + " is a class of this project, not a library: " + projectFiles(ws, own)
                    + "Read the source file directly; jnav shows only libraries (jar dependencies) and the JDK.\n";
        }
        return null;
    }

    static String projectFiles(Workspace ws, List<String> own) {
        StringBuilder sb = new StringBuilder("\n");
        for (String bin : own.subList(0, Math.min(5, own.size()))) {
            Path f = ws.projectClasses().file(bin);
            String shown = f == null ? "?" : (f.startsWith(ws.dir()) ? ws.dir().relativize(f).toString() : f.toString()).replace('\\', '/');
            sb.append("- ").append(bin).append("  ->  ").append(shown).append('\n');
        }
        return sb.toString();
    }

    static String withNote(String body, String note) {
        return note == null ? body : body + "\n\n" + note;
    }

    // ---- class ----

    static String outline(Resolver rs, ClassRef ref, boolean all, Style st) throws IOException {
        ClassModel cm = ClassModel.read(ref);
        StringBuilder sb = new StringBuilder();
        sb.append(cm.declaration()).append('\n');
        sb.append("Full name: ").append(ref.javaName()).append('\n');
        sb.append("From: ").append(rs.where(ref)).append('\n');
        String classUnavailable = rs.unavailable(rs.since(ref));
        if (classUnavailable != null) {
            sb.append("WARNING: this class appeared in Java ").append(rs.since(ref)).append(" and is ").append(classUnavailable).append(".\n");
        }
        sb.append(alsoIn(rs, ref));
        WholeClass whole = WholeClass.of(cm);
        String sf = cm.sourceFile();
        if (sf != null && !sf.endsWith(".java")) {
            sb.append("Compiled from ").append(sf).append(" (not Java): code is shown decompiled to Java.\n");
        } else if (whole != null) {
            sb.append("Code: ").append(whole.origin()).append('\n');
        } else {
            String origin = ref.container().sourceOrigin();
            sb.append("Code: ").append(origin != null ? "source available (" + origin + ")" : "no sources, code is decompiled on request").append('\n');
        }

        if (whole != null) sb.append("The whole class, private members too:\n").append(whole.code());
        List<MethodNode> methods = new ArrayList<>();
        for (MethodNode m : cm.methods(all)) if (!ClassModel.isConstructor(m)) methods.add(m);
        // "class Builder extends AbstractBuilder<Builder> {}": without the inherited methods the outline shows nothing to call
        List<Resolver.Method> inherited = methods.isEmpty() ? rs.inheritedMethods(cm) : List.of();
        MemberList members = new MemberList(rs);
        if (whole == null) members.addOwn(cm, all);
        members.addInherited(inherited);
        members.appendTo(sb, MAX_CHARS - 800 - sb.length(), ref.javaName(), st);
        if (!all && whole == null) sb.append("(public and protected members; private ones with all_members=true)\n");

        List<String> sups = new ArrayList<>();
        for (String s : cm.supertypes()) if (!s.equals("java.lang.Object")) sups.add(s.replace('$', '.'));
        if (!sups.isEmpty()) {
            sb.append(inherited.isEmpty() ? "Inherited members are not listed" : "Inherited fields and JDK methods are not listed")
                    .append("; see the supertypes: ").append(String.join(", ", sups)).append('\n');
        }
        String example = null;
        List<FieldNode> fields = cm.fields(all);
        if (!inherited.isEmpty()) example = queryWithCode(rs, ref, inherited);
        else if (whole != null) return sb.toString(); // the code of its members is above
        else if (!methods.isEmpty()) example = queryWithCode(rs, ref, methods.stream().map(m -> new Resolver.Method(cm, m)).toList());
        else if (!fields.isEmpty()) example = ref.javaName() + "." + fields.get(0).name;
        if (example != null) sb.append("Next: ").append(st.lookup(example)).append(" shows the code of a member.\n");
        return sb.toString();
    }

    /** Query for the first method with few enough overloads to be shown with code; if all have many, for one overload. */
    private static String queryWithCode(Resolver rs, ClassRef ref, List<Resolver.Method> methods) throws IOException {
        Set<String> names = new LinkedHashSet<>();
        for (Resolver.Method m : methods) names.add(m.node().name);
        for (String name : names) {
            // counts private and inherited overloads too, as the lookup will
            Resolver.MemberMatch found = rs.findMember(ref, name);
            if (found != null && found.methods().size() <= MAX_OVERLOADS_WITH_CODE) return ref.javaName() + "." + name;
        }
        return overloadQuery(ref, methods.get(0));
    }

    private static String overloadQuery(ClassRef requested, Resolver.Method m) {
        return ClassModel.isConstructor(m.node()) ? m.owner().methodQuery(m.node())
                : requested.javaName() + "." + m.node().name + "(" + String.join(", ", m.erased()) + ")";
    }

    /**
     * Other jars with the same class. Another version of the same library means the builds of the
     * workspace disagree: say which version is shown and how to see the other one.
     */
    static String alsoIn(Resolver rs, ClassRef ref) {
        List<ClassRef> refs = rs.index().refs(ref.binaryName());
        if (refs.size() < 2) return "";
        String lib = groupArtifact(ref.container().label());
        List<String> versions = new ArrayList<>();
        List<String> others = new ArrayList<>();
        Set<String> dirs = new LinkedHashSet<>();
        for (ClassRef r : refs) {
            if (r.container() == ref.container()) continue;
            if (lib != null && lib.equals(groupArtifact(r.container().label()))) {
                versions.add(rs.where(r));
                for (Container.Use u : rs.index().uses(r.container())) dirs.add(u.dir());
            } else {
                others.add(rs.where(r));
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!versions.isEmpty()) {
            sb.append("NOTE: the builds of this workspace use different versions of this library. Shown: ")
                    .append(ref.container().label()).append(". Other: ").append(String.join("; ", versions.subList(0, Math.min(5, versions.size()))))
                    .append(".\nIf your code belongs to another build, pass project_dir with its directory: ")
                    .append(String.join(" or ", dirs.stream().limit(3).toList())).append('\n');
        }
        if (!others.isEmpty()) sb.append("Also in: ").append(String.join("; ", others.subList(0, Math.min(5, others.size())))).append('\n');
        return sb.toString();
    }

    /** {@code group:artifact} of {@code group:artifact:version}, or null for the JDK. */
    static String groupArtifact(String coords) {
        int last = coords.lastIndexOf(':');
        return last > 0 && coords.indexOf(':') < last ? coords.substring(0, last) : null;
    }

    static String classList(Resolver rs, String q, List<String> classes, Style st) {
        StringBuilder sb = new StringBuilder();
        sb.append(classes.size()).append(" classes match '").append(q).append("'. Call again with the full name of the one you need:\n");
        int n = 0;
        for (String b : classes) {
            if (n++ >= 15) {
                sb.append("... and ").append(classes.size() - 15).append(" more.\n");
                break;
            }
            ClassRef r = rs.ref(b);
            sb.append("- ").append(r.javaName()).append("  (").append(kindOf(r)).append(", ").append(rs.where(r)).append(")").append(rs.sinceMark(rs.since(r))).append('\n');
        }
        sb.append("Example: ").append(st.lookup(rs.ref(classes.get(0)).javaName())).append('\n');
        return sb.toString();
    }

    static String kindOf(ClassRef r) {
        try {
            return ClassModel.read(r).kind();
        } catch (IOException e) {
            return "class";
        }
    }

    // ---- member ----

    /** The first candidate is clearly the one meant: e.g. java.util.ArrayList over java.util.Arrays.ArrayList. */
    static boolean clearlyBest(List<String> ranked) {
        return ranked.size() > 1 && Resolver.penalty(ranked.get(0)) < Resolver.penalty(ranked.get(1));
    }

    static String otherClasses(Resolver rs, String q, List<String> others, Style st) {
        StringBuilder sb = new StringBuilder("\nOther classes named '" + q + "' (call again with the full name if you meant one of them):\n");
        for (String b : others.subList(0, Math.min(5, others.size()))) {
            ClassRef r = rs.ref(b);
            sb.append("- ").append(r.javaName()).append("  (").append(rs.where(r)).append(")").append(rs.sinceMark(rs.since(r))).append('\n');
        }
        if (others.size() > 5) sb.append("... and ").append(others.size() - 5).append(" more\n");
        return sb.toString();
    }

    /** Members that mean the constructors, unless the class has a method with this name: {@code Cipher.init}. */
    private static final Set<String> CONSTRUCTOR_WORDS = Set.of("init", "constructor");

    static String memberQuery(Resolver rs, Query q, List<String> classes, Style st) throws IOException {
        boolean ctorQuery = q.member().equals("<init>");
        // Cheap pass over many candidates: which classes declare the member themselves.
        List<String> declaring = new ArrayList<>();
        for (String bin : classes.subList(0, Math.min(400, classes.size()))) {
            try {
                ClassRef ref = rs.ref(bin);
                ClassModel light = ClassModel.readLight(ref);
                boolean ctor = ctorQuery || q.member().equals(ref.simpleName());
                if (!light.methodsNamed(ctor ? "<init>" : q.member()).isEmpty() || (!ctor && light.field(q.member()) != null)) {
                    declaring.add(bin);
                }
            } catch (IOException ignored) {
                // unreadable class: skip
            }
        }
        // Otherwise the member may be inherited: walk the hierarchy of the best candidates.
        List<String> pool = declaring.isEmpty() ? classes.subList(0, Math.min(25, classes.size())) : declaring;
        List<ClassRef> having = new ArrayList<>();
        List<Resolver.MemberMatch> matches = new ArrayList<>();
        for (String bin : pool.subList(0, Math.min(25, pool.size()))) {
            ClassRef ref = rs.ref(bin);
            try {
                Resolver.MemberMatch mm = rs.findMember(ref, q.member());
                if (mm == null && CONSTRUCTOR_WORDS.contains(q.member())) mm = rs.findMember(ref, "<init>");
                if (mm != null) {
                    having.add(ref);
                    matches.add(mm);
                }
            } catch (IOException ignored) {
                // unreadable class: skip
            }
        }
        if (q.params() != null && having.size() > 1) {
            // With parameter types, the classes that have such an overload are the ones meant.
            List<ClassRef> h2 = new ArrayList<>();
            List<Resolver.MemberMatch> m2 = new ArrayList<>();
            for (int i = 0; i < having.size(); i++) {
                if (!Resolver.filterByParams(matches.get(i).methods(), q.params()).isEmpty()) {
                    h2.add(having.get(i));
                    m2.add(matches.get(i));
                }
            }
            if (!h2.isEmpty()) {
                having = h2;
                matches = m2;
            }
        }
        if (having.size() == 1) return memberView(rs, having.get(0), matches.get(0), q, st);
        List<String> havingNames = new ArrayList<>();
        for (ClassRef r : having) havingNames.add(r.binaryName());
        if (clearlyBest(havingNames)) {
            return memberView(rs, having.get(0), matches.get(0), q, st) + otherClasses(rs, q.classPart(), havingNames.subList(1, havingNames.size()), st);
        }
        String shownMember = q.member().equals("<init>") ? "constructor" : q.member();
        if (having.size() > 1) {
            long ctors = matches.stream().filter(Resolver.MemberMatch::ctor).count();
            StringBuilder sb = new StringBuilder("Several classes named '" + q.classPart() + "' have a "
                    + (ctors == having.size() ? "member 'constructor'" : "member '" + shownMember + "'" + (ctors > 0 ? " or a constructor" : ""))
                    + ". Call again with the full class name:\n");
            for (int i = 0; i < having.size(); i++) {
                ClassRef r = having.get(i);
                String next = matches.get(i).ctor() ? "new " + r.javaName() : r.javaName() + "." + q.member();
                sb.append("- ").append(r.javaName()).append("  (").append(rs.where(r)).append(")  -> ").append(st.lookup(next)).append('\n');
            }
            return sb.toString();
        }
        if (classes.size() == 1) return noSuchMember(rs, rs.ref(classes.get(0)), q.member(), st);
        StringBuilder sb = new StringBuilder("Classes named '" + q.classPart() + "' were found, but none has a member '" + shownMember + "':\n");
        for (String b : classes.subList(0, Math.min(10, classes.size()))) {
            ClassRef r = rs.ref(b);
            sb.append("- ").append(r.javaName()).append("  (").append(rs.where(r)).append(")  -> ").append(st.lookup(r.javaName())).append('\n');
        }
        return sb.toString();
    }

    static String noSuchMember(Resolver rs, ClassRef ref, String member, Style st) throws IOException {
        ClassModel cm = ClassModel.read(ref);
        StringBuilder sb = new StringBuilder();
        String shown = member.equals("<init>") ? "constructor" : "member '" + member + "'";
        sb.append(ref.javaName()).append(" (").append(rs.where(ref)).append(") has no ").append(shown)
                .append(", neither declared nor inherited.\n");
        List<String> similar = similarMembers(rs, cm, member, 10);
        if (!similar.isEmpty()) {
            sb.append("Similar members:\n");
            for (String s : similar) sb.append("  ").append(s).append('\n');
        } else {
            Set<String> names = methodNames(rs, cm);
            if (!names.isEmpty()) sb.append("Its methods: ").append(String.join(", ", names)).append('\n');
        }
        sb.append("Full list: ").append(st.lookup(ref.javaName())).append('\n');
        return sb.toString();
    }

    /** Names of the class's own methods or, if it has none, of the inherited ones. */
    static Set<String> methodNames(Resolver rs, ClassModel cm) {
        Set<String> names = new LinkedHashSet<>();
        for (MethodNode m : cm.methods(false)) if (!ClassModel.isConstructor(m)) names.add(m.name);
        if (names.isEmpty()) for (Resolver.Method m : rs.inheritedMethods(cm)) names.add(m.node().name);
        return names;
    }

    /** Members of the class and its supertypes with names close to {@code name}, as signature lines. */
    static List<String> similarMembers(Resolver rs, ClassModel cm, String name, int limit) {
        String n = name.toLowerCase(Locale.ROOT);
        int maxDist = Math.max(2, n.length() / 3);
        Map<String, Integer> scored = new LinkedHashMap<>();
        for (ClassModel c : rs.hierarchy(cm, 15)) {
            if (c != cm && c.ref.binaryName().equals("java.lang.Object")) continue;
            String in = c == cm ? "" : "   [in " + c.ref.javaName() + "]";
            for (MethodNode m : c.methods(false)) {
                if (ClassModel.isConstructor(m)) continue;
                int s = score(m.name, n, maxDist);
                if (s >= 0) scored.putIfAbsent(rs.methodLine(c, m) + in, s);
            }
            for (FieldNode f : c.fields(false)) {
                int s = score(f.name, n, maxDist);
                if (s >= 0) scored.putIfAbsent(rs.fieldLine(c, f) + in, s);
            }
            for (String e : c.enumConstants()) {
                int s = score(e, n, maxDist);
                if (s >= 0) scored.putIfAbsent("enum constant " + e + in, s);
            }
        }
        List<Map.Entry<String, Integer>> list = new ArrayList<>(scored.entrySet());
        list.sort(Map.Entry.comparingByValue(Comparator.naturalOrder()));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : list) {
            out.add(e.getKey());
            if (out.size() >= limit) break;
        }
        return out;
    }

    private static int score(String candidate, String wantedLower, int maxDist) {
        String c = candidate.toLowerCase(Locale.ROOT);
        if (c.equals(wantedLower)) return 0;
        if (wantedLower.length() >= 3 && (c.contains(wantedLower) || wantedLower.contains(c) && c.length() >= 3)) return 1;
        int d = Text.levenshtein(c, wantedLower);
        return d <= maxDist ? 1 + d : -1;
    }

    static String memberView(Resolver rs, ClassRef requested, Resolver.MemberMatch mm, Query q, Style st) {
        ClassModel cm = mm.declaring();
        String declared = cm.ref.binaryName().equals(requested.binaryName()) ? ""
                : "Declared in " + cm.ref.javaName() + " (inherited by " + requested.javaName() + ").\n";
        if (mm.field() != null) return fieldView(rs, cm, mm.field(), declared, st);

        StringBuilder sb = new StringBuilder();
        List<Resolver.Method> all = mm.methods();
        List<Resolver.Method> selected = Resolver.filterByParams(all, q.params());
        boolean inherited = false;
        for (Resolver.Method m : all) inherited |= m.owner() != all.get(0).owner();
        String owner = mm.ctor() || !inherited ? cm.ref.javaName() : requested.javaName();
        String title = mm.ctor() ? (all.size() > 1 ? "Constructors of " : "Constructor of ") + cm.ref.javaName()
                : "Method " + owner + "." + all.get(0).node().name + (all.size() > 1 ? " (" + all.size() + " overloads"
                + (inherited ? ", including inherited ones" : "") + ")" : "");
        sb.append(title).append('\n');
        if (!inherited) sb.append(declared);
        sb.append("From: ").append(rs.where(cm.ref)).append('\n');
        sb.append(alsoIn(rs, cm.ref));

        if (selected.isEmpty()) {
            sb.append("No overload with parameters (").append(String.join(", ", q.params())).append("). Available:\n");
            appendSomeOverloads(sb, rs, requested, all, st);
            return sb.toString();
        }
        if (selected.size() > MAX_OVERLOADS_WITH_CODE) {
            sb.append(selected.size()).append(" overloads; add parameter types to see the code of one:\n");
            appendAllOverloads(sb, rs, requested, selected, st);
            return sb.toString();
        }
        ClassModel lastOwner = null;
        SourceProvider.Found found = null;
        int shown = 0;
        for (Resolver.Method m : selected) {
            if (sb.length() > MAX_CHARS) {
                sb.append("\n... output limit reached; ").append(selected.size() - shown)
                        .append(" more overload(s) not shown: ask for one with parameter types.\n");
                break;
            }
            shown++;
            ClassModel oc = m.owner();
            boolean newOwner = oc != lastOwner;
            // once per owner: a decompilation still running is waited for once, and explained once
            if (newOwner) found = SourceProvider.find(oc.ref);
            SourceText stx = found.text();
            sb.append('\n');
            if (newOwner) {
                // with one owner for all overloads the header already said where they are declared
                if (inherited && !oc.ref.binaryName().equals(requested.binaryName())) {
                    sb.append("Declared in ").append(oc.ref.javaName()).append(" (inherited by ").append(requested.javaName()).append(")");
                    if (oc.ref.container() != cm.ref.container()) sb.append(", from ").append(rs.where(oc.ref));
                    sb.append('\n');
                }
                if (stx != null) sb.append("Code: ").append(stx.originLabel()).append('\n');
                lastOwner = oc;
            }
            Integer since = rs.since(oc, m.node());
            String unavailable = rs.unavailable(since);
            if (unavailable != null) {
                sb.append("WARNING: ").append(m.node().name).append(" appeared in Java ").append(since).append(" and is ")
                        .append(unavailable).append(".\n");
            }
            MemberExtractor.Range r = stx == null ? null
                    : MemberExtractor.method(stx.cu(), oc.ref.nestedPath(), m.node().name, mm.ctor(), m.erased(),
                    sameArity(oc, m.node()) == 1);
            if (r == null) sb.append(m.signature()).append('\n');
            appendCode(sb, found, r, oc, st, newOwner);
            MemberExtractor.Range field = r == null && stx != null ? accessorField(stx, oc, m.node().name) : null;
            if (field != null && sb.length() < MAX_CHARS) {
                sb.append("It is a generated accessor; the field it is based on:\n");
                appendCode(sb, stx, field, oc, st);
            }
        }
        if (selected.size() < all.size()) {
            List<Resolver.Method> rest = new ArrayList<>(all);
            rest.removeAll(selected);
            sb.append("\nOther overloads:\n");
            appendSomeOverloads(sb, rs, requested, rest, st);
        }
        return sb.toString();
    }

    private static String fieldView(Resolver rs, ClassModel cm, FieldNode f, String declared, Style st) {
        StringBuilder sb = new StringBuilder();
        sb.append("Field ").append(cm.ref.javaName()).append('.').append(f.name).append('\n').append(declared);
        sb.append("From: ").append(rs.where(cm.ref)).append('\n');
        sb.append(alsoIn(rs, cm.ref));
        sb.append("Declaration: ").append(rs.fieldLine(cm, f)).append('\n');
        SourceProvider.Found found = SourceProvider.find(cm.ref);
        SourceText stx = found.text();
        if (stx != null) sb.append("Code: ").append(stx.originLabel()).append('\n');
        MemberExtractor.Range r = stx == null ? null : MemberExtractor.field(stx.cu(), cm.ref.nestedPath(), f.name);
        appendCode(sb, found, r, cm, st, true);
        return sb.toString();
    }

    /** Overloads of the same name and parameter count declared in the method's own class. */
    static int sameArity(ClassModel owner, MethodNode m) {
        int n = 0;
        int arity = owner.erasedParams(m).size();
        for (MethodNode x : owner.methodsNamed(m.name)) if (owner.erasedParams(x).size() == arity) n++;
        return n;
    }

    /** Field behind a Lombok-style getter/setter that is not in the source ({@code getChatId} -> {@code chatId}). */
    static MemberExtractor.Range accessorField(SourceText stx, ClassModel cm, String method) {
        for (String prefix : new String[] {"get", "set", "is"}) {
            if (method.length() > prefix.length() && method.startsWith(prefix) && Character.isUpperCase(method.charAt(prefix.length()))) {
                String prop = Character.toLowerCase(method.charAt(prefix.length())) + method.substring(prefix.length() + 1);
                MemberExtractor.Range r = MemberExtractor.field(stx.cu(), cm.ref.nestedPath(), prop);
                if (r == null && prefix.equals("is")) r = MemberExtractor.field(stx.cu(), cm.ref.nestedPath(), method);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** Overloads next to something else: the list of all is one more lookup away. */
    private static void appendSomeOverloads(StringBuilder sb, Resolver rs, ClassRef requested, List<Resolver.Method> ms, Style st) {
        Resolver.Method first = ms.get(0);
        int more = appendSignatures(sb, rs, requested, ms, MAX_OTHER_OVERLOADS);
        if (more > 0) {
            String all = ClassModel.isConstructor(first.node()) ? "new " + first.owner().ref.javaName()
                    : requested.javaName() + "." + first.node().name;
            sb.append("  ... and ").append(more).append(" more, all in ").append(st.lookup(all)).append('\n');
        }
        sb.append("To see one, give its parameter types, e.g. ").append(st.lookup(overloadQuery(requested, first))).append('\n');
    }

    private static void appendAllOverloads(StringBuilder sb, Resolver rs, ClassRef requested, List<Resolver.Method> ms, Style st) {
        Resolver.Method first = ms.get(0);
        int more = appendSignatures(sb, rs, requested, ms, ms.size());
        if (more > 0) {
            sb.append("  ... and ").append(more).append(" more: give the parameter types to see one, or read ")
                    .append(st.source(first.owner().ref.topLevelBinary())).append('\n');
        }
        sb.append("To see one, give its parameter types, e.g. ").append(st.lookup(overloadQuery(requested, first))).append('\n');
    }

    /** Signatures, inherited ones marked. Returns how many overloads did not fit. */
    private static int appendSignatures(StringBuilder sb, Resolver rs, ClassRef requested, List<Resolver.Method> ms, int maxLines) {
        int more = ms.size();
        int lines = 0;
        for (Overloads.Line l : Overloads.folded(rs, ms)) {
            ClassRef owner = l.method().owner().ref;
            String in = owner.binaryName().equals(requested.binaryName()) ? "" : "   [in " + owner.javaName() + "]";
            if (++lines > maxLines || sb.length() + l.text().length() + in.length() > MAX_CHARS) break;
            sb.append("  ").append(l.text()).append(in).append('\n');
            more -= l.count();
        }
        return more;
    }

    /** @param explain whether to explain missing code in full (once per class: overloads share it) */
    static void appendCode(StringBuilder sb, SourceProvider.Found found, MemberExtractor.Range r, ClassModel cm, Style st,
                           boolean explain) {
        if (found.text() != null) {
            appendCode(sb, found.text(), r, cm, st);
            return;
        }
        sb.append(switch (found.status()) {
            case DECOMPILING -> explain
                    ? "(no sources; the code is still being decompiled: repeat this call in a minute to see it. "
                            + "The signature above is from the bytecode)\n"
                    : "(code still being decompiled, see above)\n";
            case BUSY -> explain
                    ? "(no sources; the decompiler is busy with other classes: repeat this call in a minute to see the code. "
                            + "The signature above is from the bytecode)\n"
                    : "(code not available yet, see above)\n";
            default -> "(no sources, and decompilation failed: only the signature above is available)\n";
        });
    }

    static void appendCode(StringBuilder sb, SourceText stx, MemberExtractor.Range r, ClassModel cm, Style st) {
        String file = cm.ref.topLevelBinary();
        if (r == null) {
            if (stx.cu() == null) {
                sb.append("(could not parse the code; read the file with ").append(st.source(file)).append(")\n");
            } else {
                sb.append("(not present in the ").append(stx.origin == SourceText.Origin.SOURCE ? "source" : "decompiled")
                        .append(" code: generated by the compiler, Lombok or an annotation processor; the signature above is from the bytecode)\n");
            }
            return;
        }
        String[] lines = stx.lines();
        int from = r.startLine();
        int to = r.endLine();
        int last = from - 1;
        int chars = 0;
        List<String> body = new ArrayList<>();
        for (int i = from; i <= Math.min(to, lines.length); i++) {
            chars += lines[i - 1].length() + 1;
            if (chars > MAX_CODE_CHARS) break;
            body.add(lines[i - 1]);
            last = i;
        }
        sb.append("// ").append(stx.path).append(", lines ").append(from).append('-').append(to).append('\n');
        for (String l : dedent(body)) sb.append(l).append('\n');
        if (last < to) {
            sb.append("... truncated; continue with ").append(st.source(file, last + 1, to)).append('\n');
        }
    }

    static List<String> dedent(List<String> lines) {
        int min = Integer.MAX_VALUE;
        for (String l : lines) {
            if (l.isBlank()) continue;
            int i = 0;
            while (i < l.length() && (l.charAt(i) == ' ' || l.charAt(i) == '\t')) i++;
            min = Math.min(min, i);
        }
        if (min == Integer.MAX_VALUE || min == 0) return lines;
        List<String> out = new ArrayList<>();
        for (String l : lines) out.add(l.length() >= min ? l.substring(min) : l.strip());
        return out;
    }

    // ---- nothing found ----

    /** Package part of a full class name ({@code com.x.Foo} -> {@code com.x}), or null if the name has none. */
    static String packageOf(String name) {
        String[] parts = name.split("\\.");
        int i = 0;
        while (i < parts.length && !parts[i].isEmpty() && Character.isLowerCase(parts[i].charAt(0))) i++;
        return i == 0 || i == parts.length ? null : String.join(".", Arrays.copyOfRange(parts, 0, i));
    }

    static boolean packageExists(Resolver rs, String pkg) {
        String prefix = pkg + ".";
        for (String n : rs.index().allNames()) if (n.startsWith(prefix)) return true;
        return false;
    }

    static String notFound(Resolver rs, String query, List<Query> qs, String note) {
        Set<String> sugg = new LinkedHashSet<>();
        for (Query q : qs) {
            for (String seg : q.classPart().split("\\.")) {
                if (!seg.isEmpty() && Character.isUpperCase(seg.charAt(0))) sugg.addAll(rs.fuzzy(seg, 8));
            }
        }
        if (sugg.isEmpty() && !qs.isEmpty()) sugg.addAll(rs.fuzzy(qs.get(0).classPart(), 8));
        StringBuilder sb = new StringBuilder();
        sb.append("Nothing named '").append(query.trim()).append("' was found in the project's dependencies or the JDK.\n");
        String pkg = packageOf(qs.isEmpty() ? query : qs.get(0).classPart());
        if (pkg != null && !packageExists(rs, pkg)) {
            sb.append("No class at all in package ").append(pkg).append(note == null ? ": the library that has it is not a dependency of "
                    + "this project. Add the dependency to the build file first (the user may need to approve it).\n"
                    : " in the dependency list resolved so far.\n");
        }
        if (note == null) {
            int jars = rs.index().containers().size() - 1;
            sb.append("Searched ").append(rs.index().size()).append(" classes from ").append(jars)
                    .append(" dependency jars and the JDK: there is no such class on the project's classpath.\n");
        }
        if (!sugg.isEmpty()) {
            sb.append("Similar names:\n");
            int n = 0;
            for (String b : sugg) {
                if (n++ >= 10) break;
                ClassRef r = rs.ref(b);
                sb.append("- ").append(r.javaName()).append("  (").append(rs.where(r)).append(")\n");
            }
        }
        return sb.toString();
    }
}
