package dev.jnav.ops;

import dev.jnav.index.ClassIndex;
import dev.jnav.index.Container;
import dev.jnav.workspace.Workspace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Classes of a library or a package, for a query that names one instead of a class: the first thing an agent asks about
 * an internal library it only knows from the build file ({@code com.acme:billing-client}).
 */
final class LibraryOutline {
    /** Longer lists of class names are replaced with the packages and their sizes. */
    private static final int MAX_LIST_CHARS = 6_000;
    private static final int MAX_PACKAGES = 80;
    private static final int MAX_RESOURCES = 8;
    private static final String DEFAULT_PACKAGE = "(default package)";
    /** Files most jars have, which say nothing about the library. */
    private static final Pattern USUAL_RESOURCE = Pattern.compile(
            "META-INF/(MANIFEST\\.MF|INDEX\\.LIST|maven/.*|[^/]*\\.(SF|RSA|DSA|kotlin_module))|(.*/)?(LICENSE|NOTICE|DEPENDENCIES|AL2|LGPL)[^/]*",
            Pattern.CASE_INSENSITIVE);

    /** {@code group:artifact:version}; a label without colons, the path of a jar, is an artifact without a group. */
    private record Coordinates(String group, String artifact, String version) {
        static Coordinates of(String text) {
            String[] parts = text.split(":");
            if (parts.length == 1) return new Coordinates("", text, "");
            return new Coordinates(parts[0], parts[1], parts.length > 2 ? parts[parts.length - 1] : "");
        }

        boolean isPath() {
            return group.isEmpty() && version.isEmpty();
        }

        String library() {
            return isPath() ? artifact : group + ":" + artifact;
        }

        /** What a query may call it, without {@code .jar}. */
        List<String> names() {
            if (!isPath()) return List.of(artifact, group + "." + artifact, artifact + "-" + version);
            String path = withoutJar(artifact);
            return List.of(path, path.substring(path.lastIndexOf('/') + 1));
        }
    }

    private LibraryOutline() {}

    /** {@code group:artifact} or {@code group:artifact:version}; not {@code Foo:bar}, a class with a misspelled {@code ::}. */
    static boolean isCoordinates(String query) {
        String q = Query.stripWrapping(query.trim());
        return q.matches("[\\w.-]+(:[\\w.-]+)+") && !q.matches("(?:[\\w.-]*\\.)?[A-Z]\\w*:.*");
    }

    /**
     * Null if the query names neither a library nor a package; coordinates always get an answer. {@code note}: what is
     * missing from the dependency list, see {@link Lookup#withNote}.
     */
    static String run(Resolver rs, Workspace ws, String query, String note, Style st) {
        ClassIndex ix = rs.index();
        String q = withoutJar(Query.stripWrapping(query.trim()));
        List<Container> libraries = libraries(ix, q);
        if (!libraries.isEmpty()) return library(rs, q, libraries, st);
        if (isCoordinates(q)) return noLibrary(ix, q, note) + Lookup.notSearched(ws);
        return packageClasses(rs, q.replace('/', '.').replaceFirst("[.*]+$", ""), st);
    }

    // ---- libraries ----

    private static List<Container> libraries(ClassIndex ix, String q) {
        String wanted = comparable(q.contains(":") ? Coordinates.of(q).library() : q);
        List<Container> out = new ArrayList<>();
        for (Container c : ix.containers()) {
            if (c.isJdk()) continue;
            Coordinates it = Coordinates.of(c.label());
            List<String> names = q.contains(":") ? List.of(it.library()) : it.names();
            if (names.stream().anyMatch(n -> comparable(n).equals(wanted))) out.add(c);
        }
        return out;
    }

    private static String withoutJar(String name) {
        return name.replaceFirst("(?i)\\.jar$", "");
    }

    /** Agents write an artifact as a package name: {@code com.acme.billing_client}. */
    private static String comparable(String name) {
        return name.toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static String library(Resolver rs, String q, List<Container> found, Style st) {
        Set<String> names = new LinkedHashSet<>();
        for (Container c : found) names.add(Coordinates.of(c.label()).library());
        // two jars of one path are in two builds: no versions of one library, as their paths tell nothing about that
        boolean samePath = names.size() == 1 && found.size() > 1 && Coordinates.of(found.get(0).label()).isPath();
        if (samePath) {
            StringBuilder sb = new StringBuilder(found.size() + " libraries are named '" + q + "'. Pass project_dir with the directory of the build you need:\n");
            for (Container c : found) sb.append("- ").append(rs.index().where(c)).append('\n');
            return sb.toString();
        }
        if (names.size() > 1) {
            StringBuilder sb = new StringBuilder(names.size() + " libraries are named '" + q + "'. Call again with the full name of the one you need:\n");
            for (Container c : found) sb.append("- ").append(rs.index().where(c)).append('\n');
            return sb.append("Example: ").append(st.lookup(names.iterator().next())).append('\n').toString();
        }

        String version = q.contains(":") ? Coordinates.of(q).version() : "";
        Container shown = rs.preferred(found);
        for (Container c : found) if (Coordinates.of(c.label()).version().equals(version)) shown = c;
        String shownVersion = Coordinates.of(shown.label()).version();

        StringBuilder sb = new StringBuilder();
        if (!version.isEmpty() && !version.equals(shownVersion)) {
            sb.append("The project uses version ").append(shownVersion).append(" of this library, not ").append(version).append(".\n");
        }
        sb.append("Library ").append(rs.index().where(shown)).append('\n');
        String notUsed = LibraryVersions.notUsedHere(rs, shown);
        if (notUsed != null) sb.append(notUsed);
        List<String> others = new ArrayList<>();
        for (Container c : found) if (c != shown) others.add(LibraryVersions.describe(rs, c));
        if (!others.isEmpty()) sb.append("Other versions in this workspace: ").append(Lookup.firstOf(others, 10)).append('\n');
        sb.append(resources(shown, st));

        List<String> classes = new ArrayList<>();
        for (String internal : shown.classNames()) classes.add(internal.replace('/', '.'));
        Map<String, List<String>> byPackage = byPackage(classes);
        if (byPackage.isEmpty()) return sb.append("It has no classes: such a library only brings other dependencies.\n").toString();
        sb.append(shown.sourceOrigin() != null ? "Code: source available (" + shown.sourceOrigin() + ")\n" : "Code: no sources, classes are decompiled on request\n");
        return sb.append(list(byPackage, null, st)).toString();
    }

    private static String resources(Container c, Style st) {
        List<String> names = c.resourceNames().stream().filter(r -> !USUAL_RESOURCE.matcher(r).matches()).sorted().toList();
        if (names.isEmpty()) return "";
        String more = names.size() > MAX_RESOURCES ? ", ... " + (names.size() - MAX_RESOURCES) + " more" : "";
        return "Resources: " + String.join(", ", names.subList(0, Math.min(MAX_RESOURCES, names.size()))) + more
                + " (read with " + st.source(names.get(0)) + ")\n";
    }

    private static String noLibrary(ClassIndex ix, String q, String note) {
        Coordinates wanted = Coordinates.of(comparable(q));
        List<String> similar = new ArrayList<>();
        for (Container c : ix.containers()) {
            if (c.isJdk()) continue;
            Coordinates it = Coordinates.of(comparable(c.label()));
            if (it.group().equals(wanted.group()) || it.artifact().contains(wanted.artifact())) similar.add(c.label());
        }
        return "No library '" + q + "' among the dependencies " + (note == null ? "of this project" : "resolved so far")
                + " (jars searched: " + (ix.containers().size() - 1) + ").\n"
                + (similar.isEmpty() ? "" : "Similar: " + String.join(", ", similar.subList(0, Math.min(8, similar.size()))) + "\n");
    }

    // ---- packages ----

    private static String packageClasses(Resolver rs, String pkg, Style st) {
        if (pkg.isEmpty()) return null;
        Map<Container, List<String>> byJar = new LinkedHashMap<>();
        for (String n : rs.index().allNames()) {
            if (n.startsWith(pkg + ".")) byJar.computeIfAbsent(rs.ref(n).container(), k -> new ArrayList<>()).add(n);
        }
        // a class that only another version of the library has would not compile in the module asked about
        if (rs.modules().narrowed()) byJar.keySet().removeIf(c -> LibraryVersions.usedInstead(rs, c) != null);
        Map<String, List<String>> byPackage = byPackage(byJar.values().stream().flatMap(List::stream).toList());
        if (byPackage.isEmpty()) return null;

        Set<String> from = new LinkedHashSet<>();
        for (Container c : byJar.keySet()) from.add(rs.index().where(c));
        List<String> sources = from.stream().sorted().toList();
        return "Package " + pkg + "\nFrom: " + String.join("; ", sources.subList(0, Math.min(5, sources.size())))
                + (sources.size() > 5 ? "; ... " + (sources.size() - 5) + " more" : "") + '\n'
                + list(byPackage, pkg, st);
    }

    /** Simple names of top-level classes by package, both sorted. */
    private static Map<String, List<String>> byPackage(List<String> binaryNames) {
        Map<String, List<String>> out = new TreeMap<>();
        for (String n : binaryNames.stream().sorted().toList()) {
            int dot = n.lastIndexOf('.');
            String simple = n.substring(dot + 1);
            if (simple.contains("$") || simple.equals("package-info") || simple.equals("module-info")) continue;
            out.computeIfAbsent(dot < 0 ? DEFAULT_PACKAGE : n.substring(0, dot), k -> new ArrayList<>()).add(simple);
        }
        return out;
    }

    /** All names if they are few; else those of the package {@code asked} (may be null) and the sizes of the others. */
    private static String list(Map<String, List<String>> byPackage, String asked, Style st) {
        int count = byPackage.values().stream().mapToInt(List::size).sum();
        int chars = 0;
        for (Map.Entry<String, List<String>> e : byPackage.entrySet()) {
            chars += e.getKey().length() + 2;
            for (String name : e.getValue()) chars += name.length() + 2;
        }
        boolean allNames = chars <= MAX_LIST_CHARS;

        StringBuilder sb = new StringBuilder();
        sb.append(count).append(count == 1 ? " class" : " classes").append(" (nested ones not counted)")
                .append(allNames ? "" : " in " + byPackage.size() + " packages").append(":\n");
        String named = null; // a package whose class names are shown
        if (!allNames && byPackage.containsKey(asked == null ? "" : asked)) {
            named = asked;
            sb.append(asked).append(": ").append(upTo(MAX_LIST_CHARS, byPackage.get(asked))).append('\n');
        }
        int packages = 0;
        for (Map.Entry<String, List<String>> e : byPackage.entrySet()) {
            if (e.getKey().equals(named)) continue;
            if (allNames) {
                sb.append(e.getKey()).append(": ").append(String.join(", ", e.getValue())).append('\n');
            } else if (packages++ < MAX_PACKAGES) {
                int n = e.getValue().size();
                sb.append(e.getKey()).append(" (").append(n).append(n == 1 ? " class)\n" : " classes)\n");
            }
        }
        if (packages > MAX_PACKAGES) sb.append("... and ").append(packages - MAX_PACKAGES).append(" more packages\n");

        Map.Entry<String, List<String>> first = byPackage.entrySet().iterator().next();
        String example = named != null ? named : first.getKey();
        if (allNames || named != null) {
            String simple = byPackage.get(example).get(0);
            return sb.append("Next: ").append(st.lookup(example.equals(DEFAULT_PACKAGE) ? simple : example + "." + simple))
                    .append(" shows a class.\n").toString();
        }
        return sb.append("Next: ").append(st.lookup(example)).append(" lists the classes of a package.\n").toString();
    }

    private static String upTo(int maxChars, List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (sb.length() + names.get(i).length() > maxChars) return sb + ", ... " + (names.size() - i) + " more";
            sb.append(i == 0 ? "" : ", ").append(names.get(i));
        }
        return sb.toString();
    }
}
