package dev.jnav.ops;

import dev.jnav.build.Artifact;
import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.index.JdkContainer;
import dev.jnav.util.Text;
import dev.jnav.workspace.Workspace;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code java_explain_error}: for compile errors about library classes, shows what really exists
 * (members with similar names, overloads, the right import).
 */
public final class ExplainError {
    private static final int MAX_PROBLEMS = 8;
    private static final Pattern FILE_LINE = Pattern.compile("([^\\s\\[\\]]+\\.java)(?::(\\d+)|:\\[(\\d+),\\d+\\])");
    private static final Pattern SYMBOL = Pattern.compile("symbol\\s*:\\s*(class|interface|enum|record|method|variable|constructor|static|package)\\s+(.+)");
    private static final Pattern LOCATION = Pattern.compile(
            "location\\s*:\\s*(?:(?:variable|field)\\s+\\S+\\s+of\\s+type\\s+(.+)|(class|interface|enum|record|package|@interface)\\s+(.+))");
    private static final Pattern CANNOT_APPLY = Pattern.compile("(method|constructor) (\\S+?) in (?:class|interface|enum|record) (\\S+?) cannot be applied");
    private static final Pattern NO_SUITABLE = Pattern.compile("no suitable (method|constructor) found for (\\S+?)\\(");
    private static final Pattern NOT_APPLICABLE = Pattern.compile("(?:method|constructor) ([\\w.$]+(?:<[^(]*>)?)\\.(\\w+)\\(.*is not applicable");
    private static final Pattern PKG_MISSING = Pattern.compile("package (\\S+) does not exist");
    private static final Pattern NOT_ABSTRACT = Pattern.compile("does not override abstract method (\\w+)\\((.*?)\\) in (\\S+)");
    private static final Pattern CANNOT_ACCESS = Pattern.compile("(?:cannot access|class file for) ([\\w.$]+)");
    /** Lines after "cannot find symbol" searched for its symbol: and location: lines. */
    private static final int SYMBOL_LINES = 15;
    private static final Pattern PS_ERROR_ID = Pattern.compile("\\s*\\+\\s*FullyQualifiedErrorId\\s*:\\s*NativeCommandError\\s*");
    private static final Pattern PS_CATEGORY = Pattern.compile("\\s*\\+\\s*CategoryInfo\\s*:.*");
    private static final Pattern PS_PLUS = Pattern.compile("\\s*\\+.*");
    private static final Pattern PS_MESSAGE = Pattern.compile("(\\S+) : (.*)");
    /** How many lines an ErrorRecord's message, or its CategoryInfo, may take when wrapped at the window width. */
    private static final int PS_WRAPPED_LINES = 5;

    /**
     * @param argCount number of arguments at the call site, or -1 if unknown
     * @param file     path of the failing source file as the compiler printed it, or null
     */
    record Problem(String kind, String type, String name, String where, String message, int argCount, String file) {
        Problem(String kind, String type, String name, String where, String message) {
            this(kind, type, name, where, message, -1, null);
        }

        Problem withFile(String f) {
            return new Problem(kind, type, name, where, message, argCount, f);
        }
    }

    private static final Pattern FOUND = Pattern.compile("found\s*:\s*(.*)");

    /** Counts arguments in javac's "found: String,int" / "no arguments" or in "name(String, int)". */
    static int countArgs(String s) {
        String t = Text.stripGenerics(s).trim();
        if (t.isEmpty() || t.startsWith("no arguments")) return 0;
        return Text.splitTopLevel(t, ',').size();
    }

    private ExplainError() {}

    public static String run(ClassIndex ix, Workspace ws, String output, Style st) {
        List<Problem> problems = parse(output == null ? "" : output);
        if (problems.isEmpty()) {
            return "No supported compile errors found. Supported: 'cannot find symbol', 'cannot be applied to given types', "
                    + "'no suitable method/constructor found', 'package ... does not exist', "
                    + "'does not override abstract method', 'cannot access'. Pass the compiler output including the "
                    + "'symbol:' and 'location:' lines.";
        }
        Resolver rs = new Resolver(ix, ws.javaReleases());
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Problem p : problems) {
            n++;
            sb.append('[').append(n).append("] ").append(p.where() == null ? "" : p.where() + "  ").append(p.message()).append('\n');
            try {
                sb.append(indent(explain(rs, ws, p, st)));
            } catch (IOException e) {
                sb.append("    cannot read the class: ").append(e.getMessage()).append('\n');
            }
            sb.append('\n');
        }
        return Lookup.cap(Lookup.withNote(sb.toString().trim(), ws.incompleteNote()));
    }

    static List<Problem> parse(String output) {
        String[] lines = Text.lines(withoutPowerShellErrors(output));
        Map<String, Problem> out = new LinkedHashMap<>();
        String where = null;
        String path = null;
        for (int i = 0; i < lines.length && out.size() < MAX_PROBLEMS; i++) {
            String l = clean(lines[i]);
            Matcher fl = FILE_LINE.matcher(l);
            if (fl.find()) {
                path = fl.group(1);
                String file = path.replace('\\', '/');
                file = file.substring(file.lastIndexOf('/') + 1);
                where = file + ":" + (fl.group(2) != null ? fl.group(2) : fl.group(3));
            }
            int before = out.size();
            Matcher m;
            if (l.contains("cannot find symbol")) {
                Problem p = cannotFindSymbol(lines, i, where);
                if (p != null) add(out, p);
            } else if ((m = CANNOT_APPLY.matcher(l)).find()) {
                boolean ctor = m.group(1).equals("constructor");
                String type = Text.stripGenerics(m.group(3));
                int args = -1;
                for (int j = i + 1; j < Math.min(lines.length, i + 5) && args < 0; j++) {
                    Matcher fm = FOUND.matcher(clean(lines[j]));
                    if (fm.find()) args = countArgs(fm.group(1));
                }
                add(out, new Problem("apply", type, ctor ? "<init>" : m.group(2), where,
                        m.group(1) + " " + m.group(2) + " in " + type + " cannot be applied to the given arguments", args, null));
            } else if ((m = NO_SUITABLE.matcher(l)).find()) {
                boolean ctor = m.group(1).equals("constructor");
                String name = m.group(2);
                String type = ctor ? name : null;
                for (int j = i + 1; j < Math.min(lines.length, i + 12) && type == null; j++) {
                    Matcher na = NOT_APPLICABLE.matcher(clean(lines[j]));
                    if (na.find()) type = Text.stripGenerics(na.group(1));
                }
                int open = l.indexOf('(', m.start(2));
                int close = l.lastIndexOf(')');
                int args = open >= 0 && close > open ? countArgs(l.substring(open + 1, close)) : -1;
                add(out, new Problem("apply", type, ctor ? "<init>" : name, where,
                        "no suitable " + m.group(1) + " found for " + name + (type == null || ctor ? "" : " in " + type), args, null));
            } else if ((m = PKG_MISSING.matcher(l)).find()) {
                add(out, new Problem("package", m.group(1), null, where, "package " + m.group(1) + " does not exist"));
            } else if ((m = NOT_ABSTRACT.matcher(l)).find()) {
                String type = Text.stripGenerics(m.group(3));
                add(out, new Problem("abstract", type, m.group(1), where,
                        "abstract method " + m.group(1) + "(" + m.group(2) + ") of " + type + " is not implemented"));
            } else if ((m = CANNOT_ACCESS.matcher(l)).find()) {
                add(out, new Problem("access", m.group(1), null, where, "cannot access " + m.group(1)));
            }
            if (out.size() > before && path != null) {
                String last = null;
                for (String k : out.keySet()) last = k;
                out.put(last, out.get(last).withFile(path));
            }
        }
        return new ArrayList<>(out.values());
    }

    /** The problem named by the {@code symbol:} and {@code location:} lines after line i, or null if they are not there. */
    private static Problem cannotFindSymbol(String[] lines, int i, String where) {
        String symKind = null;
        String symName = null;
        String locType = null;
        for (int j = i + 1; j < Math.min(lines.length, i + SYMBOL_LINES); j++) {
            String lj = clean(lines[j]);
            if (lj.contains("cannot find symbol") || (lj.contains("error") && FILE_LINE.matcher(lj).find())) break;
            Matcher sm = SYMBOL.matcher(lj);
            if (sm.find()) {
                symKind = sm.group(1);
                symName = sm.group(2).trim();
            }
            Matcher lm = LOCATION.matcher(lj);
            if (lm.find()) {
                if (lm.group(1) != null) locType = lm.group(1).trim();
                else if (!"package".equals(lm.group(2))) locType = lm.group(3).trim();
            }
        }
        if (symName == null) return null;
        String name = symName.contains("(") ? symName.substring(0, symName.indexOf('(')).trim() : symName;
        String type = locType == null ? null : Text.stripGenerics(locType).trim();
        String msg = "cannot find symbol: " + symKind + " " + symName + (type == null ? "" : " in " + type);
        return new Problem("symbol:" + symKind, type, name, where, msg);
    }

    private static Workspace.BuildState buildOf(Workspace ws, String file) {
        if (file == null) return null;
        String f = file.startsWith("file:") ? file.replaceFirst("^file:/*", "/") : file;
        if (f.matches("^/[A-Za-z]:[\\\\/].*")) f = f.substring(1); // Maven on Windows: /C:/x/Foo.java
        try {
            return ws.buildOf(Path.of(f));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void add(Map<String, Problem> out, Problem p) {
        out.putIfAbsent(p.kind() + "|" + p.type() + "|" + p.name(), p);
    }

    /**
     * Compiler output passed through {@code 2>&1} in Windows PowerShell 5.1: the first stderr line of a native program
     * becomes an ErrorRecord, printed as {@code <command> : <line>} (wrapped at the window width), a localized position
     * line, {@code + <code>} lines, {@code + CategoryInfo} (which may repeat the error) and
     * {@code + FullyQualifiedErrorId : NativeCommandError}. The block pushed the error's {@code location:} line out of
     * reach; here it is replaced with the original line. Other output is returned as is.
     */
    static String withoutPowerShellErrors(String output) {
        if (!output.contains("NativeCommandError")) return output;
        List<String> lines = new ArrayList<>(List.of(Text.lines(output.replace("\uFEFF", ""))));
        for (int end = 0; end < lines.size(); end++) {
            if (!PS_ERROR_ID.matcher(lines.get(end)).matches()) continue;
            int category = end - 1;
            while (category >= 0 && end - category <= PS_WRAPPED_LINES && !PS_CATEGORY.matcher(lines.get(category)).matches()) category--;
            if (category < 0 || end - category > PS_WRAPPED_LINES || !PS_CATEGORY.matcher(lines.get(category)).matches()) {
                lines.remove(end--); // not the usual layout: drop only the line that is surely PowerShell's
                continue;
            }
            int top = category; // the first "+ <code>" line
            while (top > 0 && PS_PLUS.matcher(lines.get(top - 1)).matches()) top--;
            int position = top - 1;
            int start = -1;
            for (int i = position - 1; i >= 0 && position - i <= PS_WRAPPED_LINES; i--) {
                String l = lines.get(i);
                if (!PS_PLUS.matcher(l).matches() && PS_MESSAGE.matcher(l).matches()) {
                    start = i;
                    break;
                }
            }
            int last = end + 1 < lines.size() && lines.get(end + 1).isBlank() ? end + 1 : end;
            if (start < 0) {
                lines.subList(top, last + 1).clear(); // keep what is above: it may be a line of its own
                end = top - 1;
                continue;
            }
            Matcher m = PS_MESSAGE.matcher(lines.get(start));
            StringBuilder message = new StringBuilder(m.matches() ? m.group(2) : lines.get(start));
            // Undo the wrapping: a wrapped piece is as long as the window is wide, the longest line of the block.
            // The line just above the "+" lines is the position line (or the last piece of it), never the message.
            int width = 0;
            for (int i = start; i <= end; i++) width = Math.max(width, lines.get(i).length());
            for (int i = start + 1; i < position && lines.get(i - 1).length() >= width; i++) message.append(lines.get(i));
            lines.subList(start, last + 1).clear();
            lines.add(start, message.toString());
            end = start;
        }
        return String.join("\n", lines);
    }

    private static String clean(String l) {
        return l.replaceFirst("^\\s*\\[(ERROR|WARNING|INFO)]\\s*", "").replaceFirst("^\\s*e:\\s*", "").trim();
    }

    private static String indent(String s) {
        StringBuilder sb = new StringBuilder();
        for (String l : Text.lines(s.stripTrailing())) sb.append("    ").append(l).append('\n');
        return sb.toString();
    }

    static String explain(Resolver rs, Workspace ws, Problem p, Style st) throws IOException {
        String kind = p.kind();
        if (kind.equals("package")) return explainPackage(rs, ws, p.type(), p.file());
        if (kind.equals("access")) return explainClass(rs, ws, p.type(), st);
        if (kind.equals("symbol:class") || kind.equals("symbol:interface") || kind.equals("symbol:enum") || kind.equals("symbol:record")) {
            return explainClass(rs, ws, p.name(), st);
        }
        if (p.type() == null) {
            if (p.name() != null && !p.name().isEmpty() && Character.isUpperCase(p.name().charAt(0))) return explainClass(rs, ws, p.name(), st);
            return "The error does not name the class; pass the full compiler output with the 'location:' line.\n";
        }
        List<String> classes = rs.findClasses(p.type());
        if (classes.isEmpty()) {
            List<String> own = ws.projectClasses().find(p.type());
            String s = own.isEmpty()
                    ? p.type() + " is not a class from the dependencies or the JDK (probably project code); jnav covers only dependencies.\n"
                    : p.type() + " is a class of this project; read its source file:" + Lookup.projectFiles(ws, own);
            if (kind.startsWith("symbol:variable") && Character.isUpperCase(p.name().charAt(0))) s += explainClass(rs, ws, p.name(), st);
            return s;
        }
        ClassRef ref = rs.ref(classes.get(0));
        if (classes.size() > 1 && p.name() != null && !kind.equals("abstract")) {
            // Several classes with this simple name: the one that has the member is the one the code uses.
            for (String b : classes.subList(0, Math.min(25, classes.size()))) {
                if (rs.findMember(rs.ref(b), p.name()) != null) {
                    ref = rs.ref(b);
                    break;
                }
            }
        }
        ClassModel cm = ClassModel.read(ref);
        String head = ref.javaName() + " (" + rs.where(ref) + ")";

        if (kind.equals("abstract")) return abstractMethods(rs, cm, head);

        Resolver.MemberMatch mm = rs.findMember(ref, p.name());
        if (mm != null && !mm.methods().isEmpty()) return overloads(rs, ref, head, mm, p, st);
        if (mm != null && mm.field() != null) {
            return "Field exists: " + rs.fieldLine(mm.declaring(), mm.field()) + " (in " + mm.declaring().ref.javaName()
                    + "). Check visibility and static/instance access.\n";
        }
        return noSuchMember(rs, cm, head, p.name(), st);
    }

    private static String abstractMethods(Resolver rs, ClassModel cm, String head) {
        StringBuilder sb = new StringBuilder("Abstract methods of " + head + " to implement:\n");
        for (ClassModel c : rs.hierarchy(cm, 15)) {
            for (MethodNode m : c.methods(false)) {
                if ((m.access & Opcodes.ACC_ABSTRACT) != 0) sb.append("  ").append(rs.methodLine(c, m)).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * Overloads (or constructors) of the member the failing call used; with the call's argument count known, those
     * that take that many arguments.
     */
    private static String overloads(Resolver rs, ClassRef ref, String head, Resolver.MemberMatch mm, Problem p, Style st) {
        StringBuilder sb = new StringBuilder();
        boolean inherited = false;
        for (Resolver.Method m : mm.methods()) inherited |= !m.owner().ref.binaryName().equals(ref.binaryName());
        String what = mm.ctor() ? "Constructors of " + head
                : "Overloads of " + ref.javaName() + "." + p.name() + (inherited ? ", including inherited ones" : "");
        List<Resolver.Method> shown = mm.methods();
        if (p.argCount() >= 0) {
            List<Resolver.Method> same = new ArrayList<>();
            for (Resolver.Method m : mm.methods()) if (m.erased().size() == p.argCount()) same.add(m);
            String n = p.argCount() + " parameter" + (p.argCount() == 1 ? "" : "s");
            if (!same.isEmpty()) {
                shown = same;
                what += " with " + n;
            } else {
                what += " (none of them takes " + n + ", as in the failing call)";
            }
        }
        sb.append(what).append(":\n");
        for (Resolver.Method m : shown.subList(0, Math.min(12, shown.size()))) {
            sb.append("  ").append(rs.methodLine(m));
            if (!m.owner().ref.binaryName().equals(ref.binaryName())) sb.append("   [in ").append(m.owner().ref.javaName()).append(']');
            sb.append('\n');
        }
        if (shown.size() > 12) sb.append("  ... and ").append(shown.size() - 12).append(" more\n");
        if (shown.size() < mm.methods().size()) {
            sb.append("  (").append(mm.methods().size() - shown.size()).append(" other overloads take a different number of parameters)\n");
        }
        sb.append("Code: ").append(st.lookup(mm.ctor() ? "new " + ref.javaName() : ref.javaName() + "." + p.name())).append('\n');
        return sb.toString();
    }

    private static String noSuchMember(Resolver rs, ClassModel cm, String head, String name, Style st) {
        StringBuilder sb = new StringBuilder(head + " has no member '" + name + "', neither declared nor inherited.\n");
        List<String> similar = Lookup.similarMembers(rs, cm, name, 8);
        if (!similar.isEmpty()) {
            sb.append("Similar members:\n");
            for (String s : similar) sb.append("  ").append(s).append('\n');
        } else {
            Set<String> names = new LinkedHashSet<>();
            for (MethodNode m : cm.methods(false)) if (!ClassModel.isConstructor(m)) names.add(m.name);
            if (!names.isEmpty()) sb.append("Its methods: ").append(String.join(", ", names)).append('\n');
        }
        sb.append("All members: ").append(st.lookup(cm.ref.javaName())).append('\n');
        return sb.toString();
    }

    static String explainClass(Resolver rs, Workspace ws, String name, Style st) {
        List<String> classes = rs.findClasses(name);
        if (!classes.isEmpty()) {
            StringBuilder sb = new StringBuilder("Found on the classpath:\n");
            for (String b : classes.subList(0, Math.min(8, classes.size()))) {
                ClassRef r = rs.ref(b);
                sb.append("  import ").append(r.javaName()).append(";   // ").append(rs.where(r))
                        .append(rs.sinceMark(rs.since(r))).append('\n');
            }
            ClassRef first = rs.ref(classes.get(0));
            String unavailable = rs.unavailable(rs.since(first));
            if (unavailable != null) {
                sb.append("WARNING: ").append(first.javaName()).append(" appeared in Java ").append(rs.since(first)).append(" and is ")
                        .append(unavailable).append(". An import will not fix the error: use an API that exists in that Java release.\n");
            }
            sb.append("Details: ").append(st.lookup(rs.ref(classes.get(0)).javaName())).append('\n');
            return sb.toString();
        }
        List<String> own = ws.projectClasses().find(name);
        if (!own.isEmpty()) {
            StringBuilder sb = new StringBuilder("A class of this project (not a library):\n");
            for (String b : own.subList(0, Math.min(5, own.size()))) sb.append("  import ").append(b).append(";\n");
            sb.append("Source:").append(Lookup.projectFiles(ws, own));
            sb.append("If it is in another module, check that this module depends on it.\n");
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder("No class '" + name + "' on the project's classpath.\n");
        List<String> similar = rs.fuzzy(name, 6);
        if (!similar.isEmpty()) {
            sb.append("Similar classes:\n");
            for (String b : similar) {
                ClassRef r = rs.ref(b);
                sb.append("  ").append(r.javaName()).append("   // ").append(rs.where(r)).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * "package X does not exist": which jar has the package, which builds use it and how, and, when the
     * failing file is known, whether its own build has the dependency at all.
     */
    static String explainPackage(Resolver rs, Workspace ws, String pkg, String file) {
        String prefix = pkg + ".";
        Map<Container, String> hits = new LinkedHashMap<>();
        for (String n : rs.index().allNames()) {
            if (n.startsWith(prefix) && n.indexOf('.', prefix.length()) < 0) {
                for (ClassRef r : rs.index().refs(n)) hits.putIfAbsent(r.container(), n);
            }
        }
        if (!hits.isEmpty() && hits.keySet().stream().allMatch(Container::isJdk)) {
            String module = JdkContainer.get().moduleOfPackage(pkg);
            Integer since = rs.packageSince(pkg);
            String unavailable = rs.unavailable(since);
            if (unavailable != null) {
                return "Package " + pkg + " is part of the JDK since Java " + since + " and is " + unavailable + ".\n"
                        + "No dependency can add it: use an API that exists in that Java release.\n";
            }
            return "Package " + pkg + " is part of the JDK" + (module == null ? "" : " (module " + module + ")") + ", not of a library.\n"
                    + (module == null ? "" : "If the project has module-info.java, add 'requires " + module + ";' to it. ")
                    + "Check also the compiler's release/target setting.\n";
        }
        if (!hits.isEmpty()) {
            StringBuilder sb = new StringBuilder("Package " + pkg + " is in:\n");
            int k = 0;
            for (Map.Entry<Container, String> e : hits.entrySet()) {
                if (k++ >= 5) break;
                sb.append("  ").append(rs.index().where(e.getKey())).append("   e.g. ").append(e.getValue().replace('$', '.')).append('\n');
            }
            sb.append(buildAdvice(rs.index(), hits.keySet(), buildOf(ws, file)));
            return sb.toString();
        }
        String last = pkg.substring(pkg.lastIndexOf('.') + 1);
        Set<String> similar = new TreeSet<>();
        for (String n : rs.index().allNames()) {
            int dot = n.lastIndexOf('.');
            if (dot <= 0) continue;
            String p = n.substring(0, dot);
            if (p.equals(last) || p.endsWith("." + last)) similar.add(p);
            if (similar.size() >= 8) break;
        }
        StringBuilder sb = new StringBuilder("No package " + pkg + " on the project's classpath: no dependency has it. "
                + "Add the library that provides it to the build file (the user may need to approve it).\n");
        if (!similar.isEmpty()) {
            sb.append("Packages with the same last name (e.g. javax -> jakarta after a migration):\n");
            for (String s : similar) sb.append("  ").append(s).append('\n');
        }
        return sb.toString();
    }

    /** What to change so that the build of the failing file gets the package; general advice when that build is unknown. */
    private static String buildAdvice(ClassIndex ix, Set<Container> containers, Workspace.BuildState b) {
        if (b == null) {
            return "If the failing file is in a module or build that does not declare this dependency, add it there; "
                    + "if the dependency is test-only or runtime-only, change its scope (Maven) or configuration (Gradle) "
                    + "to compile / implementation.\n";
        }
        List<Container.Use> uses = new ArrayList<>();
        List<Container> inBuild = new ArrayList<>();
        for (Container c : containers) {
            if (c.isJdk()) continue;
            for (Container.Use u : ix.uses(c)) {
                if (u.dir().equals(b.root.dir().toString())) {
                    uses.add(u);
                    inBuild.add(c);
                }
            }
        }
        if (uses.isEmpty()) {
            Container any = containers.iterator().next();
            return "It is NOT a dependency of build " + b.name + ", where the failing file is: add "
                    + (any.isJdk() ? "the JDK module" : any.label()) + " to that build file (other builds of the workspace "
                    + "do not share their dependencies).\n";
        }
        Container.Use best = Collections.min(uses, Comparator.comparingInt(Container.Use::rank));
        String scope = Artifact.scopeNote(best.rank(), best.scope());
        if (scope != null) {
            return "In build " + b.name + " it is " + scope + ": change the scope (Maven) or configuration (Gradle) of "
                    + inBuild.get(uses.indexOf(best)).label() + " to compile / implementation if main code needs it.\n";
        }
        return "It is on the main compile classpath of build " + b.name + ". In a multi-module build, "
                + "check that the module of the failing file declares the dependency itself.\n";
    }
}
