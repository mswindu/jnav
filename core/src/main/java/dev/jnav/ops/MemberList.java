package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Members of a class in its outline. A long list folds overloads first, then shows only a few of each name, and is cut only
 * after that; whatever is left out is counted and named, so that no method looks absent.
 */
final class MemberList {
    /** A list up to this size is shown as it is. */
    private static final int PLAIN_CHARS = 6_000;
    /** Overloads shown of a name that has more than {@link Lookup#MAX_OVERLOADS_WITH_CODE}, if the list would be cut. */
    private static final int FEW = 3;
    /** Room for the names of methods that are not shown, if even they do not all fit. */
    private static final int MIN_CHARS_FOR_NAMES = 6_000;

    private enum Detail { EACH, FOLDED, FEW_OF_A_NAME }

    private record Section(String title, String indent, List<Resolver.Method> methods) {}

    /**
     * @param method        one of the methods the line is about; null for other lines
     * @param moreOverloads whether the line stands for overloads that are not shown
     */
    private record Row(String text, Resolver.Method method, boolean moreOverloads) {
        int chars() {
            return text.length() + 1;
        }
    }

    private final Resolver rs;
    private final List<Row> typesAndFields = new ArrayList<>();
    private final List<Section> sections = new ArrayList<>();

    MemberList(Resolver rs) {
        this.rs = rs;
    }

    void addOwn(ClassModel cm, boolean all) {
        List<String> consts = cm.enumConstants();
        if (!consts.isEmpty()) {
            add("Enum constants: " + String.join(", ", consts.subList(0, Math.min(80, consts.size())))
                    + (consts.size() > 80 ? ", ... (" + consts.size() + " total)" : ""));
        }
        List<String> nested = cm.nestedClasses(all);
        if (!nested.isEmpty()) add("Nested types: " + String.join(", ", nested));
        List<FieldNode> fields = cm.fields(all);
        if (!fields.isEmpty()) add("Fields:");
        for (FieldNode f : fields) add("  " + rs.fieldLine(cm, f));

        List<Resolver.Method> ctors = new ArrayList<>();
        List<Resolver.Method> methods = new ArrayList<>();
        for (MethodNode m : cm.methods(all)) (ClassModel.isConstructor(m) ? ctors : methods).add(new Resolver.Method(cm, m));
        if (!ctors.isEmpty() && !cm.kind().equals("enum")) sections.add(new Section("Constructors:", "  ", ctors));
        if (!methods.isEmpty()) sections.add(new Section("Methods (" + methods.size() + "):", "  ", methods));
    }

    void addInherited(List<Resolver.Method> inherited) {
        if (inherited.isEmpty()) return;
        sections.add(new Section("Methods: none of its own, inherited (" + inherited.size() + "):", "", List.of()));
        Map<ClassModel, List<Resolver.Method>> byOwner = new LinkedHashMap<>();
        for (Resolver.Method m : inherited) byOwner.computeIfAbsent(m.owner(), k -> new ArrayList<>()).add(m);
        byOwner.forEach((owner, methods) -> sections.add(new Section("  From " + owner.ref.javaName() + ":", "    ", methods)));
    }

    private void add(String line) {
        typesAndFields.add(new Row(line, null, false));
    }

    /** @param className full name of the class the outline is about, for the hints */
    void appendTo(StringBuilder sb, int maxChars, String className, Style st) {
        List<Row> rows = rows(Detail.EACH);
        if (chars(rows) > PLAIN_CHARS) rows = rows(Detail.FOLDED);
        if (chars(rows) > maxChars) rows = rows(Detail.FEW_OF_A_NAME);
        int shown = fitting(rows, maxChars);
        for (Row r : rows.subList(0, shown)) sb.append(r.text()).append('\n');
        appendHints(sb, rows, className, st);
        if (shown == rows.size()) return;

        sb.append("... ").append(rows.size() - shown).append(" more lines not shown. Look up a member directly, e.g. ")
                .append(st.lookup(className + ".methodName")).append('\n');
        Set<String> names = methodNames(rows.subList(shown, rows.size()));
        if (names.isEmpty()) return;
        String list = String.join(", ", names);
        int room = Math.max(MIN_CHARS_FOR_NAMES, maxChars - chars(rows.subList(0, shown)));
        if (list.length() > room) {
            list = list.substring(0, list.lastIndexOf(", ", room));
            list += ", and " + (names.size() - list.split(", ").length) + " more";
        }
        sb.append("Methods in the lines not shown (").append(names.size()).append("): ").append(list).append('\n');
    }

    /** How many rows to show so that the names of the methods in the others fit too. */
    private static int fitting(List<Row> rows, int maxChars) {
        if (chars(rows) <= maxChars) return rows.size();
        int shown = 0;
        int chars = 0;
        while (chars + rows.get(shown).chars() <= maxChars) chars += rows.get(shown++).chars();
        while (shown > 0 && chars > maxChars - MIN_CHARS_FOR_NAMES
                && chars + String.join(", ", methodNames(rows.subList(shown, rows.size()))).length() > maxChars) {
            chars -= rows.get(--shown).chars();
        }
        return shown;
    }

    private static int chars(List<Row> rows) {
        return rows.stream().mapToInt(Row::chars).sum();
    }

    private List<Row> rows(Detail detail) {
        List<Row> out = new ArrayList<>(typesAndFields);
        for (Section s : sections) {
            out.add(new Row(s.title(), null, false));
            List<Overloads.Line> lines = detail == Detail.EACH ? Overloads.each(rs, s.methods()) : Overloads.folded(rs, s.methods());
            Map<String, List<Overloads.Line>> byName = new HashMap<>();
            for (Overloads.Line l : lines) byName.computeIfAbsent(l.method().node().name, k -> new ArrayList<>()).add(l);
            for (Overloads.Line l : lines) {
                List<Overloads.Line> sameName = byName.get(l.method().node().name);
                int at = sameName.indexOf(l);
                if (detail != Detail.FEW_OF_A_NAME || at < FEW || sameName.size() <= Lookup.MAX_OVERLOADS_WITH_CODE) {
                    out.add(new Row(s.indent() + l.text(), l.method(), false));
                } else if (at == FEW) {
                    int more = sameName.subList(FEW, sameName.size()).stream().mapToInt(Overloads.Line::count).sum();
                    out.add(new Row(s.indent() + "... " + more + " more overloads of " + shownName(l.method()), l.method(), true));
                }
            }
        }
        return out;
    }

    /** How to see all overloads: one example for methods and one for constructors, whose queries look different. */
    private static void appendHints(StringBuilder sb, List<Row> rows, String className, Style st) {
        boolean methodHint = false;
        for (Row r : rows) {
            if (!r.moreOverloads()) continue;
            if (ClassModel.isConstructor(r.method().node())) {
                sb.append("All constructors: ").append(st.lookup("new " + className)).append('\n');
            } else if (!methodHint) {
                sb.append("All overloads of a method, e.g. ").append(st.lookup(className + "." + r.method().node().name)).append('\n');
                methodHint = true;
            }
        }
    }

    private static Set<String> methodNames(List<Row> rows) {
        Set<String> names = new LinkedHashSet<>();
        for (Row r : rows) if (r.method() != null) names.add(shownName(r.method()));
        return names;
    }

    /** A constructor goes by the name of its class. */
    private static String shownName(Resolver.Method m) {
        return ClassModel.isConstructor(m.node()) ? m.owner().ref.simpleName() : m.node().name;
    }
}
