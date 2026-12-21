package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassRef;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Members of a class in its outline. A long list folds overloads first, then shortens very long lines, then shows only a few
 * of each name, and is cut only after that, fields before methods; whatever is left out is counted and named, so that no
 * member looks absent.
 */
final class MemberList {
    /** A list up to this size is shown as it is. */
    private static final int PLAIN_CHARS = 6_000;
    /** A longer list is cut. Of 68,000 public classes on a real classpath 204 have one, half of them a list over 12,000. */
    private static final int MAX_CHARS = 10_000;
    /** Nested types in a list: an ANTLR parser has 270 of them, other classes up to 3,300 characters. */
    private static final int MAX_NESTED_CHARS = 4_000;
    private static final int MAX_CONSTANTS = 80;
    /** Constants of an enum with their arguments. */
    private static final int MAX_CONSTANTS_CHARS = 3_000;
    /** Overloads shown of a name that has more than {@link Lookup#MAX_OVERLOADS_WITH_CODE}, if the list would be cut. */
    private static final int FEW = 3;
    /** Room for the names of methods that are not shown, if even they do not all fit. */
    private static final int MIN_CHARS_FOR_NAMES = 6_000;
    /** Room for fields and their names after a list of methods that leaves less. */
    private static final int MIN_CHARS_FOR_FIELDS = 1_000;

    private enum Detail { EACH, FOLDED, LONG_LINES_SHORTENED, FEW_OF_A_NAME }

    private record Section(String title, String indent, List<Resolver.Method> methods) {}

    /**
     * A line about a member, or a title if both {@code method} and {@code field} are null.
     *
     * @param method     one of the methods the line is about
     * @param field      name of the field the line is about
     * @param incomplete whether a lookup of the method shows more: overloads that are not listed, or all parameters
     */
    private record Row(String text, Resolver.Method method, String field, boolean incomplete) {
        static Row title(String text) {
            return new Row(text, null, null, false);
        }

        int chars() {
            return text.length() + 1;
        }

        boolean isTitle() {
            return method == null && field == null;
        }

        String name() {
            return field != null ? field : shownName(method);
        }
    }

    private final Resolver rs;
    /** Enum constants and nested types, one line each. */
    private final List<Row> constantsAndTypes = new ArrayList<>();
    private final List<Row> fields = new ArrayList<>();
    private final List<Section> sections = new ArrayList<>();

    MemberList(Resolver rs) {
        this.rs = rs;
    }

    void addOwn(ClassModel cm, boolean all) {
        List<String> consts = cm.enumConstants();
        if (!consts.isEmpty()) constantsAndTypes.add(Row.title(enumConstants(cm, consts)));
        List<String> nested = cm.nestedClasses(all);
        if (!nested.isEmpty()) constantsAndTypes.add(Row.title("Nested types: " + joined(nested, MAX_NESTED_CHARS)));
        for (FieldNode f : cm.fields(all)) {
            if (fields.isEmpty()) fields.add(Row.title("Fields:"));
            fields.add(new Row("  " + rs.fieldLine(cm, f), null, f.name, false));
        }

        List<Resolver.Method> ctors = new ArrayList<>();
        List<Resolver.Method> methods = new ArrayList<>();
        for (MethodNode m : cm.methods(all)) (ClassModel.isConstructor(m) ? ctors : methods).add(new Resolver.Method(cm, m));
        if (!ctors.isEmpty() && !cm.kind().equals("enum")) sections.add(new Section("Constructors:", "  ", ctors));
        if (!methods.isEmpty()) sections.add(new Section("Methods (" + methods.size() + "):", "  ", methods));
    }

    /** With their arguments, where the default of a setting is found, unless that makes the line too long. */
    private static String enumConstants(ClassModel cm, List<String> names) {
        ClassModel.EnumConstants with = cm.enumConstantsWithArguments();
        if (with != null) {
            String parameters = with.parameters().isEmpty() ? "" : " (" + String.join(", ", with.parameters()) + ")";
            String line = "Enum constants" + parameters + ": " + firstConstants(with.constants());
            if (line.length() <= MAX_CONSTANTS_CHARS) return line;
        }
        return "Enum constants: " + firstConstants(names);
    }

    private static String firstConstants(List<String> constants) {
        return String.join(", ", constants.subList(0, Math.min(MAX_CONSTANTS, constants.size())))
                + (constants.size() > MAX_CONSTANTS ? ", ... (" + constants.size() + " total)" : "");
    }

    void addInherited(List<Resolver.Method> inherited) {
        if (inherited.isEmpty()) return;
        sections.add(new Section("Methods: none of its own, inherited (" + inherited.size() + "):", "", List.of()));
        Map<ClassModel, List<Resolver.Method>> byOwner = new LinkedHashMap<>();
        for (Resolver.Method m : inherited) byOwner.computeIfAbsent(m.owner(), k -> new ArrayList<>()).add(m);
        byOwner.forEach((owner, methods) -> sections.add(new Section("  From " + owner.ref.javaName() + ":", "    ", methods)));
    }

    /** @param ref the class the outline is about, for the hints */
    void appendTo(StringBuilder sb, ClassRef ref, Style st) throws IOException {
        int othersChars = chars(constantsAndTypes) + chars(fields);
        List<Row> methods = methodRows(Detail.EACH);
        if (othersChars + chars(methods) > PLAIN_CHARS) methods = methodRows(Detail.FOLDED);
        append(sb, constantsAndTypes);
        if (othersChars + chars(methods) <= MAX_CHARS) {
            append(sb, fields);
            append(sb, methods);
            return;
        }

        // methods before fields now: a class with hundreds of constants must not lose its methods
        int room = Math.max(MIN_CHARS_FOR_NAMES, MAX_CHARS - chars(constantsAndTypes));
        methods = methodRows(Detail.LONG_LINES_SHORTENED);
        if (chars(methods) > room) methods = methodRows(Detail.FEW_OF_A_NAME);
        int shownMethods = fitting(methods, room);
        append(sb, methods.subList(0, shownMethods));
        appendOverloadHints(sb, methods, ref, st);
        List<Row> hiddenMethods = methods.subList(shownMethods, methods.size());
        room -= chars(methods.subList(0, shownMethods));
        String methodNames = names("Methods", hiddenMethods, room);

        room = Math.max(MIN_CHARS_FOR_FIELDS, room - methodNames.length());
        int shownFields = fitting(fields, room);
        append(sb, fields.subList(0, shownFields));
        List<Row> hiddenFields = fields.subList(shownFields, fields.size());
        String fieldNames = names("Fields", hiddenFields, room - chars(fields.subList(0, shownFields)));
        if (methodNames.isEmpty() && fieldNames.isEmpty()) return;

        sb.append("... more members not shown.");
        String example = exampleOf(hiddenMethods, hiddenFields, ref);
        if (example != null) sb.append(" Look up one directly, e.g. ").append(st.lookup(example));
        sb.append('\n').append(methodNames).append(fieldNames);
    }

    /** How many rows to show so that the names of the members in the others fit too. No title stands last. */
    private static int fitting(List<Row> rows, int maxChars) {
        if (chars(rows) <= maxChars) return rows.size();
        int shown = 0;
        int chars = 0;
        while (chars + rows.get(shown).chars() <= maxChars) chars += rows.get(shown++).chars();
        while (shown > 0 && (rows.get(shown - 1).isTitle() || chars > maxChars - MIN_CHARS_FOR_NAMES
                && chars + String.join(", ", distinctNames(rows.subList(shown, rows.size()))).length() > maxChars)) {
            chars -= rows.get(--shown).chars();
        }
        return shown;
    }

    /** A line that names the members of the rows, as many as fit; empty if there are none. */
    private static String names(String what, List<Row> hidden, int maxChars) {
        Set<String> names = distinctNames(hidden);
        if (names.isEmpty()) return "";
        // names, not methods: some overloads of a name may be shown
        String count = names.size() + (names.size() == 1 ? " name" : " names");
        return what + " in the lines not shown (" + count + "): " + joined(names, maxChars) + "\n";
    }

    /** The items, as many as fit, and the number of the others. */
    private static String joined(Collection<String> items, int maxChars) {
        String list = String.join(", ", items);
        if (list.length() <= maxChars) return list;
        int cut = list.lastIndexOf(", ", maxChars);
        if (cut < 0) return items.size() + " more";
        String fitting = list.substring(0, cut);
        return fitting + ", and " + (items.size() - fitting.split(", ").length) + " more";
    }

    private static Set<String> distinctNames(List<Row> rows) {
        Set<String> names = new LinkedHashSet<>();
        for (Row r : rows) if (!r.isTitle()) names.add(r.name());
        return names;
    }

    /** Query for the first member not shown that a query can name; null if there is none. */
    private String exampleOf(List<Row> methods, List<Row> fields, ClassRef ref) throws IOException {
        for (Row r : methods) if (!r.isTitle()) return methodQuery(r.method(), ref);
        for (Row r : fields) {
            // a method with the same name would be found instead
            Resolver.MemberMatch found = r.isTitle() ? null : rs.findMember(ref, r.field());
            // with a dot the name could be one of a nested class: Companion of a Kotlin class
            if (found != null && found.field() != null) return ref.javaName() + "#" + r.field();
        }
        return null;
    }

    /** A constructor goes by the name of its class. */
    private static String shownName(Resolver.Method m) {
        return ClassModel.isConstructor(m.node()) ? m.owner().ref.simpleName() : m.node().name;
    }

    private static String methodQuery(Resolver.Method m, ClassRef ref) {
        return ClassModel.isConstructor(m.node()) ? "new " + ref.javaName() : ref.javaName() + "." + m.node().name;
    }

    private static void append(StringBuilder sb, List<Row> rows) {
        for (Row r : rows) sb.append(r.text()).append('\n');
    }

    private static int chars(List<Row> rows) {
        return rows.stream().mapToInt(Row::chars).sum();
    }

    private List<Row> methodRows(Detail detail) {
        List<Row> out = new ArrayList<>();
        for (Section s : sections) {
            out.add(Row.title(s.title()));
            List<Overloads.Line> lines = detail == Detail.EACH ? Overloads.each(rs, s.methods()) : Overloads.folded(rs, s.methods());
            Map<String, List<Overloads.Line>> byName = new HashMap<>();
            for (Overloads.Line l : lines) byName.computeIfAbsent(l.method().node().name, k -> new ArrayList<>()).add(l);
            for (Overloads.Line l : lines) {
                List<Overloads.Line> sameName = byName.get(l.method().node().name);
                int at = sameName.indexOf(l);
                if (detail != Detail.FEW_OF_A_NAME || at < FEW || sameName.size() <= Lookup.MAX_OVERLOADS_WITH_CODE) {
                    String text = detail.compareTo(Detail.LONG_LINES_SHORTENED) < 0 ? l.text() : l.shortened();
                    out.add(new Row(s.indent() + text, l.method(), null, !text.equals(l.text())));
                } else if (at == FEW) {
                    int more = sameName.subList(FEW, sameName.size()).stream().mapToInt(Overloads.Line::count).sum();
                    out.add(new Row(s.indent() + "... " + more + " more overloads of " + shownName(l.method()), l.method(), null, true));
                }
            }
        }
        return out;
    }

    /** How to see all overloads: one example for methods and one for constructors, whose queries look different. */
    private static void appendOverloadHints(StringBuilder sb, List<Row> rows, ClassRef ref, Style st) {
        Resolver.Method constructor = null;
        Resolver.Method method = null;
        for (Row r : rows) {
            if (!r.incomplete()) continue;
            if (ClassModel.isConstructor(r.method().node())) constructor = r.method();
            else if (method == null) method = r.method();
        }
        if (constructor != null) sb.append("All constructors: ").append(st.lookup(methodQuery(constructor, ref))).append('\n');
        if (method != null) sb.append("All overloads and parameters of a method, e.g. ").append(st.lookup(methodQuery(method, ref))).append('\n');
    }
}
