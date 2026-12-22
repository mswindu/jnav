package dev.jnav.ops;

import dev.jnav.build.BuildDiscovery;
import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.source.Members;
import dev.jnav.source.SourceProvider;
import dev.jnav.source.SourceText;
import dev.jnav.workspace.ProjectClasses;
import dev.jnav.workspace.Workspace;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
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
        String note = ws.incompleteNote(ix);
        if (LibraryOutline.isCoordinates(query)) return answer(LibraryOutline.run(ix, ws, query, note, st), note);
        // Exact case for every reading first: "RestClient.builder" is the method builder(), not RestClient.Builder.
        String found = tryInterpretations(rs, ws, qs, all, st, false);
        // a dotted package name before names in another case: "io.netty" is not a member of java.lang.IO
        if (found == null && query.contains(".")) found = LibraryOutline.run(ix, ws, query, note, st);
        if (found == null) found = tryInterpretations(rs, ws, qs, all, st, true);
        if (found != null) return answer(found, note);
        String redirect = projectRedirect(ws, qs, note);
        if (redirect != null) return redirect;
        String library = LibraryOutline.run(ix, ws, query, note, st);
        return answer(library != null ? library : notFound(rs, ws, query, qs, note), note);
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
                    body = MemberSearch.run(rs, q, classes, st);
                }
            } catch (IOException e) {
                body = "Cannot read the class: " + e.getMessage();
            }
            String ownClass = classes.size() == 1 || clearlyBest(classes) ? ownClassNote(rs, ws, rs.ref(classes.get(0))) : "";
            if (!ownClass.isEmpty()) return ownClass + body;
            List<ProjectClasses.SourceFile> own = ws.projectClasses().find(q.classPart());
            if (!own.isEmpty()) {
                body += "\nThe project itself also has a " + (onlyJava(own) ? "class" : "source file") + " with this name: " + projectFiles(ws, own);
            }
            return body;
        }
        return null;
    }

    /**
     * For a class of a jar that the project's main code has too: a module that depends on a released version of another one.
     * The code of the jar may be older than the one in the project. Empty for other classes.
     */
    static String ownClassNote(Resolver rs, Workspace ws, ClassRef ref) {
        Path file = ref.container().isJdk() ? null : ws.projectClasses().mainSource(ref.topLevelBinary());
        return file == null ? "" : "NOTE: the project itself has the source of this class: " + pathInWorkspace(ws, file)
                + ". Read that file for the project's own code. Below is the class of the dependency " + rs.where(ref)
                + ", which may be another version.\n";
    }

    /** Hard limit for any answer: a weak model must never get a flood of text. */
    public static final int HARD_LIMIT = 24_000;
    private static final int MAX_NOTE_CHARS = 4_000;

    public static String cap(String text) {
        return text == null ? null : cap(text, HARD_LIMIT);
    }

    static String cap(String text, int limit) {
        if (text.length() <= limit) return text;
        int cut = text.lastIndexOf('\n', limit - 200) + 1;
        if (cut < limit / 2) cut = limit - 200;
        return text.substring(0, cut) + (text.charAt(cut - 1) == '\n' ? "" : "\n")
                + "... answer cut: " + cut + " of " + text.length() + " characters shown. Ask for less: one method with "
                + "parameter types, or java_source with from_line/to_line.\n";
    }

    /** The answer within the limit, with the note (or null) that it may be incomplete: the note is never cut off. */
    static String answer(String body, String note) {
        if (note == null) return cap(body);
        String n = note;
        if (n.length() > MAX_NOTE_CHARS) { // a folder with a hundred builds that are not allowed to run
            int cut = Math.max(n.lastIndexOf('\n', MAX_NOTE_CHARS), MAX_NOTE_CHARS / 2);
            n = n.substring(0, cut) + "\n... this note is longer: jnav status names all builds";
        }
        return withNote(cap(body, HARD_LIMIT - n.length() - 2), n);
    }

    /** Answer for a class that no jar has but the project itself: where its source file is. Null if no project class matches. */
    static String projectRedirect(Workspace ws, List<Query> qs, String note) {
        ws.rescanSources();
        for (Query q : qs) {
            List<ProjectClasses.SourceFile> own = ws.projectClasses().find(q.classPart());
            if (own.isEmpty()) continue;
            String what = q.member() == null ? "'" + q.classPart() + "'" : "'" + q.classPart() + "' (asked for '" + q.member() + "')";
            if (!onlyJava(own)) {
                return answer(what + " is not in the project's dependencies or the JDK, but the project itself has a source file with this name: "
                        + projectFiles(ws, own) + "Read the file (in Kotlin, Scala and Groovy its classes may have other names); "
                        + "jnav shows only libraries (jar dependencies) and the JDK.\n", note);
            }
            String redirect = what + " is a class of this project, not a library: " + projectFiles(ws, own)
                    + "Read the source file directly; jnav shows only libraries (jar dependencies) and the JDK.\n";
            // a library that is not resolved yet may have a class of the same simple name, but none of the same full name
            return q.classPart().equals(own.get(0).name()) ? redirect : answer(redirect, note);
        }
        return null;
    }

    static boolean onlyJava(List<ProjectClasses.SourceFile> own) {
        return own.stream().allMatch(ProjectClasses.SourceFile::isJava);
    }

    static String projectFiles(Workspace ws, List<ProjectClasses.SourceFile> own) {
        StringBuilder sb = new StringBuilder("\n");
        for (ProjectClasses.SourceFile s : own.subList(0, Math.min(5, own.size()))) {
            sb.append("- ").append(s.name() == null ? "" : s.name() + "  ->  ").append(pathInWorkspace(ws, s.file())).append('\n');
        }
        if (own.size() > 5) sb.append("... and ").append(own.size() - 5).append(" more\n");
        return sb.toString();
    }

    static String pathInWorkspace(Workspace ws, Path f) {
        return (f.startsWith(ws.dir()) && !f.equals(ws.dir()) ? ws.dir().relativize(f) : f).toString().replace('\\', '/');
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
        members.appendTo(sb, ref, st);
        if (!all && whole == null) sb.append("(public and protected members; private ones with ").append(st.allMembers()).append(")\n");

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
        else if (cm.kind().equals("enum")) return sb.toString(); // its first method is values(), which has no code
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
                    .append(ref.container().label()).append(". Other: ").append(firstOf(versions, 5))
                    .append(".\nIf your code belongs to another build, pass project_dir with its directory: ")
                    .append(String.join(" or ", dirs.stream().limit(3).toList()))
                    .append(dirs.size() > 3 ? " (or one of " + (dirs.size() - 3) + " more, see jnav status)" : "").append('\n');
        }
        if (!others.isEmpty()) sb.append("Also in: ").append(firstOf(others, 5)).append('\n');
        return sb.toString();
    }

    static String firstOf(List<String> items, int max) {
        return String.join("; ", items.subList(0, Math.min(max, items.size()))) + (items.size() > max ? "; ... and " + (items.size() - max) + " more" : "");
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

    /** @param params parameter types in the query, or null */
    static String noSuchMember(Resolver rs, ClassRef ref, String member, List<String> params, Style st) throws IOException {
        String shown = member.equals("<init>") ? "constructor" : "member '" + member + "'";
        return ref.javaName() + " (" + rs.where(ref) + ") has no " + shown + ", neither declared nor inherited.\n"
                + SimilarMembers.describe(rs, ClassModel.read(ref), member, params)
                + "Full list: " + st.lookup(ref.javaName()) + "\n";
    }

    /** Names of the class's own methods or, if it has none, of the inherited ones. */
    static Set<String> methodNames(Resolver rs, ClassModel cm) {
        Set<String> names = new LinkedHashSet<>();
        for (MethodNode m : cm.methods(false)) if (!ClassModel.isConstructor(m)) names.add(m.name);
        if (names.isEmpty()) for (Resolver.Method m : rs.inheritedMethods(cm)) names.add(m.node().name);
        return names;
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
            Members.Range r = stx == null ? null
                    : stx.members().method(oc.ref.nestedPath(), m.node().name, m.erased(), sameArity(oc, m.node()) == 1);
            if (r == null) sb.append(m.signature()).append('\n');
            appendCode(sb, found, r, oc, st, newOwner);
            Members.Range field = r == null && stx != null && stx.members().complete() ? accessorField(stx, oc, m.node().name) : null;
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
        Members.Range r = stx == null ? null : stx.members().field(cm.ref.nestedPath(), f.name);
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
    static Members.Range accessorField(SourceText stx, ClassModel cm, String method) {
        for (String prefix : new String[] {"get", "set", "is"}) {
            if (method.length() > prefix.length() && method.startsWith(prefix) && Character.isUpperCase(method.charAt(prefix.length()))) {
                String prop = Character.toLowerCase(method.charAt(prefix.length())) + method.substring(prefix.length() + 1);
                Members.Range r = stx.members().field(cm.ref.nestedPath(), prop);
                if (r == null && prefix.equals("is")) r = stx.members().field(cm.ref.nestedPath(), method);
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
    static void appendCode(StringBuilder sb, SourceProvider.Found found, Members.Range r, ClassModel cm, Style st,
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

    static void appendCode(StringBuilder sb, SourceText stx, Members.Range r, ClassModel cm, Style st) {
        String file = cm.ref.topLevelBinary();
        if (r == null) {
            if (!stx.members().complete()) {
                sb.append("(could not parse all of the code, so the code of this member was not found; the signature above is from the bytecode; "
                        + "read the file with ").append(st.source(file)).append(")\n");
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
        // room for what follows the code: the other overloads, a note about incomplete results
        int maxChars = Math.min(MAX_CODE_CHARS, HARD_LIMIT - 2_000 - sb.length());
        List<String> body = new ArrayList<>();
        for (int i = from; i <= Math.min(to, lines.length); i++) {
            chars += lines[i - 1].length() + 1;
            if (chars > maxChars) break;
            body.add(lines[i - 1]);
            last = i;
        }
        sb.append("// ").append(stx.path).append(", lines ").append(from).append('-').append(to).append('\n');
        for (String l : dedent(body)) sb.append(l).append('\n');
        if (last < to) {
            sb.append("... ").append(to - last).append(to - last == 1 ? " more line" : " more lines").append("; continue with ").append(st.source(file, last + 1, to)).append('\n');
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

    static String notFound(Resolver rs, Workspace ws, String query, List<Query> qs, String note) {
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
        boolean unknownPackage = pkg != null && !packageExists(rs, pkg);
        String own = perhapsOwnCode(ws, pkg, qs);
        if (own != null) sb.append(own);
        String notSearched = notSearched(ws);
        sb.append(notSearched);
        if (unknownPackage) {
            sb.append(own == null && notSearched.isEmpty() ? "No" : "Otherwise: no").append(" class at all in package ").append(pkg);
            if (note == null) {
                sb.append(": the library that has it is not a dependency of this project. Add the dependency to the build file first "
                        + "(the user may need to approve it).\n");
            } else {
                sb.append(" in the dependency list resolved so far.\n");
            }
        }
        if (own == null && (pkg == null || unknownPackage) && ws.projectClasses().classesInAnyFile()) {
            sb.append("jnav knows the project's own classes by the names of their files: it does not find one that is declared in a file "
                    + "with another name. If it may be the project's class, search the sources for it.\n");
        }
        if (note == null) {
            int jars = rs.index().containers().size() - 1;
            sb.append("Searched ").append(rs.index().size()).append(" classes from ").append(jars)
                    .append(" dependency jars and the JDK: there is no such class on the ")
                    .append(notSearched.isEmpty() ? "project's classpath.\n" : "classpath of what was searched.\n");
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

    /** Names {@link Workspace#notSearched} in an answer that something does not exist; empty if there is nothing to name. */
    static String notSearched(Workspace ws) {
        List<Path> builds = new ArrayList<>(ws.notSearched());
        List<Path> parts = builds.stream().filter(d -> !BuildDiscovery.runsAlone(d)).toList();
        builds.removeAll(parts);
        String out = "";
        if (!builds.isEmpty()) {
            out += "Not searched: " + firstOf(builds.stream().map(d -> pathInWorkspace(ws, d)).toList(), 5)
                    + (builds.size() == 1 ? ", a build of its own with other dependencies. If your code is there, pass project_dir with its directory: "
                            : ", builds of their own with other dependencies. If your code is in one of them, pass project_dir with its directory, for example ")
                    + builds.get(0) + "\n";
        }
        if (!parts.isEmpty()) {
            out += "Not searched: " + firstOf(parts.stream().map(d -> pathInWorkspace(ws, d)).toList(), 5)
                    + (parts.size() == 1 ? ", an included build without a settings file: Gradle cannot open it alone. Its build file names its dependencies.\n"
                            : ", included builds without a settings file: Gradle cannot open them alone. Their build files name their dependencies.\n");
        }
        return out;
    }

    /** What speaks for a class of the project that jnav cannot find for sure by the names of its files, or null. */
    private static String perhapsOwnCode(Workspace ws, String pkg, List<Query> qs) {
        for (Query q : qs) {
            List<ProjectClasses.SourceFile> files = ws.projectClasses().findInAnyPackage(q.classPart());
            if (!files.isEmpty()) {
                return "The project itself has a source file with this name in another folder than the package you asked for:"
                        + projectFiles(ws, files) + "If you mean this class, read the file: jnav shows only libraries (jar dependencies) and the JDK.\n";
            }
        }
        Path folder = pkg == null ? null : ws.projectClasses().folderOf(pkg);
        return folder == null ? null : "The project itself has code in package " + pkg + " (" + pathInWorkspace(ws, folder)
                + "), but no source file of this name. If you mean a class of the project, it is declared in a file with another name, "
                + "or not generated yet: search the project's sources for it.\n";
    }
}
