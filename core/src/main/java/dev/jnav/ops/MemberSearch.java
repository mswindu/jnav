package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassRef;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Answers {@code Builder.build}: a member of a class that is named without its package, when hundreds of classes may have
 * that name. Not all of them are read, and the answer says which were not.
 */
final class MemberSearch {
    /** Classes searched for a member declared in them; each takes about a millisecond. */
    private static final int MAX_SEARCHED = 400;
    /** Classes whose supertypes are read too, and that are listed in an answer. */
    private static final int MAX_LISTED = 25;
    /** Members that mean the constructors, unless the class has a method with this name: {@code Cipher.init}. */
    private static final Set<String> CONSTRUCTOR_WORDS = Set.of("init", "constructor");

    private record Match(ClassRef ref, Resolver.MemberMatch member) {}

    private final Resolver rs;
    private final Query q;
    private final List<String> classes;
    private final Style st;
    private final List<String> searched;
    private final List<String> declaring = new ArrayList<>();
    /** Those of {@link #declaring} that have an overload with the parameter types of the query. */
    private final List<String> withParams = new ArrayList<>();
    private boolean constructors;

    private MemberSearch(Resolver rs, Query q, List<String> classes, Style st) {
        this.rs = rs;
        this.q = q;
        this.classes = classes;
        this.st = st;
        this.searched = classes.subList(0, Math.min(MAX_SEARCHED, classes.size()));
    }

    /** @param classes binary names of the classes with the name in the query, best first; at least one */
    static String run(Resolver rs, Query q, List<String> classes, Style st) throws IOException {
        return new MemberSearch(rs, q, classes, st).answer();
    }

    private String answer() throws IOException {
        findDeclaring();
        List<String> meant = withParams.isEmpty() ? declaring : withParams;
        // if no class declares the member, the best of them may inherit it
        List<Match> matches = matches(declaring.isEmpty() ? classes : meant);
        if (matches.isEmpty() && classes.size() == 1) return Lookup.noSuchMember(rs, rs.ref(classes.get(0)), q.member(), q.params(), st);

        String limits = notShown(meant) + inheriting(meant);
        if (!limits.isEmpty()) limits = "\n" + limits;
        if (matches.isEmpty() && Lookup.clearlyBest(classes)) {
            return Lookup.noSuchMember(rs, rs.ref(classes.get(0)), q.member(), q.params(), st)
                    + Lookup.otherClasses(rs, q.classPart(), classes.subList(1, classes.size()), st) + limits;
        }
        if (matches.isEmpty()) return noneHas() + limits;
        Match best = matches.get(0);
        if (matches.size() == 1) return Lookup.memberView(rs, best.ref(), best.member(), q, st) + limits;
        List<String> names = matches.stream().map(m -> m.ref().binaryName()).toList();
        if (Lookup.clearlyBest(names)) {
            return Lookup.memberView(rs, best.ref(), best.member(), q, st)
                    + Lookup.otherClasses(rs, q.classPart(), names.subList(1, names.size()), st) + limits;
        }
        return severalHave(matches) + limits;
    }

    private void findDeclaring() {
        for (String bin : searched) {
            try {
                ClassRef ref = rs.ref(bin);
                ClassModel light = ClassModel.readLight(ref);
                boolean ctor = q.member().equals("<init>") || q.member().equals(ref.simpleName());
                constructors |= ctor;
                List<MethodNode> methods = light.methodsNamed(ctor ? "<init>" : q.member());
                if (!methods.isEmpty() || (!ctor && light.field(q.member()) != null)) declaring.add(bin);
                if (hasParams(methods.stream().map(m -> new Resolver.Method(light, m)).toList())) withParams.add(bin);
            } catch (IOException ignored) {
                // unreadable class: skip
            }
        }
    }

    private boolean hasParams(List<Resolver.Method> methods) {
        return q.params() != null && !Resolver.filterByParams(methods, q.params()).isEmpty();
    }

    /** The first classes that have the member, declared or inherited; with parameter types, those with such an overload if any. */
    private List<Match> matches(List<String> candidates) {
        List<Match> out = new ArrayList<>();
        for (String bin : candidates.subList(0, Math.min(MAX_LISTED, candidates.size()))) {
            ClassRef ref = rs.ref(bin);
            try {
                Resolver.MemberMatch member = rs.findMember(ref, q.member());
                if (member == null && CONSTRUCTOR_WORDS.contains(q.member())) member = rs.findMember(ref, "<init>");
                if (member != null) out.add(new Match(ref, member));
            } catch (IOException ignored) {
                // unreadable class: skip
            }
        }
        List<Match> fitting = out.stream().filter(m -> hasParams(m.member().methods())).toList();
        return fitting.isEmpty() ? out : fitting;
    }

    private String shownMember() {
        return q.member().equals("<init>") ? "constructor" : q.member();
    }

    private String severalHave(List<Match> matches) {
        long ctors = matches.stream().filter(m -> m.member().ctor()).count();
        String what = ctors == matches.size() ? "member 'constructor'" : "member '" + shownMember() + "'" + (ctors > 0 ? " or a constructor" : "");
        StringBuilder sb = new StringBuilder("Several classes named '" + q.classPart() + "' have a " + what
                + ". Call again with the full class name:\n");
        for (Match m : matches) {
            ClassRef r = m.ref();
            String next = m.member().ctor() ? "new " + r.javaName() : r.javaName() + "." + q.member();
            sb.append("- ").append(r.javaName()).append("  (").append(rs.where(r)).append(")  -> ").append(st.lookup(next)).append('\n');
        }
        return sb.toString();
    }

    private String noneHas() throws IOException {
        StringBuilder sb = new StringBuilder(classes.size() > MAX_LISTED
                ? "None of the " + MAX_LISTED + " checked classes named '" + q.classPart() + "' has a member '" + shownMember() + "':\n"
                : "Classes named '" + q.classPart() + "' were found, but none has a member '" + shownMember() + "':\n");
        for (String b : classes.subList(0, Math.min(10, classes.size()))) {
            ClassRef r = rs.ref(b);
            sb.append("- ").append(r.javaName()).append("  (").append(rs.where(r)).append(LibraryVersions.elsewhereShort(rs, r, q.member()))
                    .append(")  -> ").append(st.lookup(r.javaName())).append('\n');
        }
        if (classes.size() > 10) sb.append("... and ").append(classes.size() - 10).append(" more\n");
        return sb.toString();
    }

    /** Classes that declare the member but are not listed, and classes that were not read; empty if there are none. */
    private String notShown(List<String> meant) {
        int notListed = Math.max(0, meant.size() - MAX_LISTED);
        // without a class that declares the member, only the listed ones were checked, together with their supertypes
        int checked = declaring.isEmpty() ? Math.min(MAX_LISTED, classes.size()) : searched.size();
        if (notListed == 0 && checked == classes.size()) return "";
        List<String> facts = new ArrayList<>();
        if (notListed > 0) {
            facts.add((checked < classes.size() ? "At least " : "") + notListed + " more " + classesNamed(notListed)
                    + (notListed == 1 ? " declares it." : " declare it."));
        }
        if (checked < classes.size()) {
            facts.add("Only the first " + checked + " of " + classes.size() + " " + classesNamed(classes.size()) + " were checked.");
        }
        String other = rs.ref(notListed > 0 ? meant.get(MAX_LISTED) : classes.get(checked)).javaName();
        return String.join(" ", facts) + "\nTo see another one, give its full name, e.g. "
                + st.lookup(constructors ? "new " + other : other + "." + q.member()) + "\n";
    }

    /** Classes that do not declare the member but inherit it: whoever asks for Date.getTime may mean java.sql.Date. */
    private String inheriting(List<String> meant) {
        if (declaring.isEmpty() || constructors) return "";
        List<String> others = new ArrayList<>(searched);
        others.removeAll(meant);
        if (others.size() > MAX_LISTED) {
            return others.size() + " other " + classesNamed(others.size()) + " do not declare it; whether they inherit it was not checked.\n";
        }
        List<String> heirs = matches(others).stream()
                .filter(m -> !m.member().ctor() && (withParams.isEmpty() || hasParams(m.member().methods())))
                .map(m -> m.ref().javaName()).toList();
        return heirs.isEmpty() ? "" : "Inherited by " + heirs.size() + " other " + classesNamed(heirs.size()) + ": " + Lookup.firstOf(heirs, 3) + ".\n";
    }

    private String classesNamed(int count) {
        return (count == 1 ? "class" : "classes") + " named '" + q.classPart() + "'";
    }
}
