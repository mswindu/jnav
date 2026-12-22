package dev.jnav.ops;

import dev.jnav.build.Artifact;
import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.index.JdkContainer;
import dev.jnav.util.NetworkPaths;
import dev.jnav.util.Text;
import dev.jnav.workspace.ProjectClasses;
import dev.jnav.workspace.Workspace;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code java_explain_error}: for compile errors about library classes, shows what really exists
 * (members with similar names, overloads, the right import).
 *
 * <p>Frozen since 2026-12: bugs are fixed, nothing new is added. In three long runs with an agent it was never called, although
 * compilation failed 33 times. The tool stays, because its name is in the settings and instructions of users.
 */
public final class ExplainError {
    private static final int MAX_PROBLEMS = 8;
    /** Compilers print shorter lines; the patterns need minutes for a line of some hundred thousand characters. */
    private static final int MAX_LINE_CHARS = 4_000;
    private static final long MAX_SOURCE_BYTES = 1 << 20;
    private static final Pattern FILE_LINE = Pattern.compile("(?<![^\\s\\[\\]])([^\\s\\[\\]]+\\.java)(?::(\\d+)|:\\[(\\d+),\\d+\\])");
    /**
     * A path at the start of the line may contain spaces ({@code C:\Users\John Smith\...}); javac and Maven put it there.
     * It must start like a path: a timestamp or a log prefix before it is not part of it.
     */
    private static final Pattern FILE_LINE_START = Pattern.compile(
            "^((?:[A-Za-z]:[\\\\/]|/|\\.{1,2}[\\\\/]|[\\w.$-]+[\\\\/]|[\\w$-]+\\.java)(?:.*?\\.java)?)(?::(\\d+)|:\\[(\\d+),\\d+\\])");
    /** The caret javac prints under the echoed source line. */
    private static final Pattern CARET = Pattern.compile("\\s*\\^\\s*");
    private static final Pattern SYMBOL = Pattern.compile("symbol\\s*:\\s*(class|interface|enum|record|method|variable|constructor|static|package)\\s+(.+)");
    private static final Pattern LOCATION = Pattern.compile(
            "location\\s*:\\s*(?:(?:variable|field)\\s+\\S+\\s+of\\s+type\\s+(.+)|(class|interface|enum|record|package|@interface)\\s+(.+))");
    private static final Pattern CANNOT_APPLY = Pattern.compile("(method|constructor) (\\S+?) in (class|interface|enum|record) (\\S+?) cannot be applied");
    private static final Pattern NO_SUITABLE = Pattern.compile("no suitable (method|constructor) found for (\\S+?)\\(");
    /** {@code method Builder.baseUrl(String) is not applicable}; generic methods: {@code Mapper.<T#1>readValue(...)}. */
    private static final Pattern NOT_APPLICABLE = Pattern.compile(
            "(?:method|constructor) ([\\w.$]+(?:<[^(]*>)?)\\.(?:<[^>]*>)?(\\w+)\\((.*)\\)\\s*is not applicable");
    private static final Pattern REQUIRED = Pattern.compile("required\\s*:\\s*(.*)");
    /** Lines after "no suitable method" searched for the overloads javac tried. */
    private static final int TRIED_LINES = 40;
    private static final String NOT_ON_CLASSPATH = " on the project's classpath";
    private static final Pattern PKG_MISSING = Pattern.compile("package (\\S+) does not exist");
    private static final Pattern NOT_ABSTRACT = Pattern.compile("does not override abstract method (\\w+)\\((.*?)\\) in (\\S+)");
    private static final Pattern CANNOT_ACCESS = Pattern.compile("(?:cannot access|class file for) ([\\w.$]+)");
    /** A type name inside the argument types of a call: {@code org.x.Options} and {@code Class} in {@code org.x.Options,Class<T>}. */
    private static final Pattern TYPE_NAME = Pattern.compile("(?:\\w+\\.)*[A-Z]\\w*");
    private static final int MAX_ARGUMENT_TYPES = 4;
    private static final int MAX_OFFERED_METHODS = 25;
    /** Methods that say what a type holds, not what it can do. */
    private static final Pattern PLAIN_METHOD = Pattern.compile("(?:get|set|is)[A-Z].*|equals|hashCode|toString");
    /** Lines after "cannot find symbol" searched for its symbol: and location: lines. */
    private static final int SYMBOL_LINES = 15;
    private static final Pattern PS_ERROR_ID = Pattern.compile("\\s*\\+\\s*FullyQualifiedErrorId\\s*:\\s*NativeCommandError\\s*");
    private static final Pattern PS_CATEGORY = Pattern.compile("\\s*\\+\\s*CategoryInfo\\s*:.*");
    private static final Pattern PS_PLUS = Pattern.compile("\\s*\\+.*");
    private static final Pattern PS_MESSAGE = Pattern.compile("(\\S+) : (.*)");
    /** How many lines an ErrorRecord's message, or its CategoryInfo, may take when wrapped at the window width. */
    private static final int PS_WRAPPED_LINES = 5;

    /**
     * @param typeKind what javac calls the type: class, interface, enum, record, @interface; or null
     * @param argCount number of arguments at the call site, or -1 if unknown
     * @param site     where the error is, or null
     * @param tried    simple parameter types of the overloads javac says it tried (empty if none)
     * @param arguments argument types of a call of a missing method as javac printed them; empty if unknown
     */
    record Problem(String kind, String type, String typeKind, String name, String where, String message, int argCount,
                   Site site, List<List<String>> tried, String arguments) {
        Problem(String kind, String type, String name, String where, String message) {
            this(kind, type, null, name, where, message, -1, null, List.of(), "");
        }

        Problem at(Site s) {
            return new Problem(kind, type, typeKind, name, where, message, argCount, s, tried, arguments);
        }

        String file() {
            return site == null ? null : site.file();
        }

        int line() {
            return site == null ? -1 : site.line();
        }

        String code() {
            return site == null ? null : site.code();
        }
    }

    /**
     * @param file path of the failing source file as the compiler printed it
     * @param line its line number, or -1
     * @param code the source line javac printed under the error (Maven does not), or null
     */
    record Site(String file, int line, String code) {}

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
        Resolver rs = new Resolver(ix, ws.modules());
        TypeChoice types = new TypeChoice(rs, ws);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Problem p : problems.subList(0, Math.min(MAX_PROBLEMS, problems.size()))) {
            StringBuilder one = new StringBuilder();
            one.append('[').append(n + 1).append("] ").append(p.where() == null ? "" : p.where() + "  ").append(p.message()).append('\n');
            try {
                one.append(indent(explain(rs, ws, types, p, st)));
            } catch (IOException e) {
                one.append("    cannot read the class: ").append(e.getMessage()).append('\n');
            }
            if (n > 0 && sb.length() + one.length() > Lookup.MAX_CHARS) break;
            sb.append(Lookup.cap(one.toString(), Lookup.MAX_CHARS)).append('\n');
            n++;
        }
        String explained = n == problems.size() ? ""
                : "Explained: the first " + n + " of " + problems.size() + " different errors. Fix them, build again and pass the new output.\n\n";
        String notSearched = sb.indexOf(NOT_ON_CLASSPATH) < 0 ? "" : Lookup.notSearched(ws) + "\n";
        return Lookup.answer(explained + notSearched.stripLeading() + sb.toString().trim(), ws.incompleteNote(ix));
    }

    static List<Problem> parse(String output) {
        String[] lines = Text.lines(withoutPowerShellErrors(output));
        for (int i = 0; i < lines.length; i++) if (lines[i].length() > MAX_LINE_CHARS) lines[i] = lines[i].substring(0, MAX_LINE_CHARS);
        Map<String, Problem> out = new LinkedHashMap<>();
        String where = null;
        Site site = null;
        for (int i = 0; i < lines.length; i++) {
            String l = clean(lines[i]);
            Matcher fl = FILE_LINE_START.matcher(l);
            boolean fileLine = fl.find();
            if (!fileLine) {
                fl = FILE_LINE.matcher(l);
                fileLine = fl.find();
            }
            if (fileLine) {
                String path = fl.group(1);
                String file = path.replace('\\', '/');
                file = file.substring(file.lastIndexOf('/') + 1);
                String number = fl.group(2) != null ? fl.group(2) : fl.group(3);
                where = file + ":" + number;
                site = new Site(path, Integer.parseInt(number), echoedCode(lines, i));
            } else if (site != null && site.code() != null) {
                site = new Site(site.file(), site.line(), null); // the echoed line belongs to the error line only
            }
            int before = out.size();
            Matcher m;
            if (l.contains("cannot find symbol")) {
                Problem p = cannotFindSymbol(lines, i, where);
                if (p != null) add(out, p);
            } else if ((m = CANNOT_APPLY.matcher(l)).find()) {
                boolean ctor = m.group(1).equals("constructor");
                String type = Text.stripGenerics(m.group(4));
                int args = -1;
                List<List<String>> tried = new ArrayList<>();
                for (int j = i + 1; j < Math.min(lines.length, i + 5) && !startsAnotherError(lines[j]); j++) {
                    Matcher fm = FOUND.matcher(clean(lines[j]));
                    if (fm.find() && args < 0) args = countArgs(fm.group(1));
                    Matcher rm = REQUIRED.matcher(clean(lines[j]));
                    if (rm.find()) tried.add(paramTypes(rm.group(1)));
                }
                add(out, new Problem("apply", type, m.group(3), ctor ? "<init>" : m.group(2), where,
                        m.group(1) + " " + m.group(2) + " in " + type + " cannot be applied to the given arguments", args, null, tried, ""));
            } else if ((m = NO_SUITABLE.matcher(l)).find()) {
                boolean ctor = m.group(1).equals("constructor");
                String name = m.group(2);
                String type = ctor ? name : null;
                List<List<String>> tried = new ArrayList<>();
                for (int j = i + 1; j < Math.min(lines.length, i + TRIED_LINES) && !startsAnotherError(lines[j]); j++) {
                    Matcher na = NOT_APPLICABLE.matcher(clean(lines[j]));
                    if (!na.find()) continue;
                    if (type == null) type = Text.stripGenerics(na.group(1));
                    tried.add(paramTypes(na.group(3)));
                }
                int open = l.indexOf('(', m.start(2));
                int close = l.lastIndexOf(')');
                int args = open >= 0 && close > open ? countArgs(l.substring(open + 1, close)) : -1;
                add(out, new Problem("apply", type, null, ctor ? "<init>" : name, where,
                        "no suitable " + m.group(1) + " found for " + name + (type == null || ctor ? "" : " in " + type), args, null, tried, ""));
            } else if ((m = PKG_MISSING.matcher(l)).find()) {
                add(out, new Problem("package", m.group(1), null, where, "package " + m.group(1) + " does not exist"));
            } else if ((m = NOT_ABSTRACT.matcher(l)).find()) {
                String type = Text.stripGenerics(m.group(3));
                add(out, new Problem("abstract", type, m.group(1), where,
                        "abstract method " + m.group(1) + "(" + m.group(2) + ") of " + type + " is not implemented"));
            } else if ((m = CANNOT_ACCESS.matcher(l)).find()) {
                add(out, new Problem("access", m.group(1), null, where, "cannot access " + m.group(1)));
            }
            if (out.size() > before && site != null) {
                String last = null;
                for (String k : out.keySet()) last = k;
                out.put(last, out.get(last).at(site));
            }
        }
        return new ArrayList<>(out.values());
    }

    /** The source line javac printed under the error on line i (with a caret below it), or null. */
    private static String echoedCode(String[] lines, int i) {
        if (i + 2 >= lines.length || !CARET.matcher(lines[i + 2]).matches()) return null;
        return lines[i + 1].strip();
    }

    /** A line that names a source file and line starts the next error: the lines of this one end before it. */
    private static boolean startsAnotherError(String line) {
        return FILE_LINE.matcher(clean(line)).find();
    }

    /** {@code String,Class<T#1>} or {@code java.lang.String, java.lang.Class<T>} as simple erased names: String, Class. */
    private static List<String> paramTypes(String params) {
        String t = params.trim();
        if (t.isEmpty() || t.startsWith("no arguments")) return List.of();
        List<String> out = new ArrayList<>();
        for (String p : Text.splitTopLevel(t, ',')) {
            String simple = Text.lastSegment(Text.stripGenerics(p).replaceAll("#\\d+", "").replace("...", "[]").trim());
            out.add(simple);
        }
        return out;
    }

    /** The problem named by the {@code symbol:} and {@code location:} lines after line i, or null if they are not there. */
    private static Problem cannotFindSymbol(String[] lines, int i, String where) {
        String symKind = null;
        String symName = null;
        String locType = null;
        String locKind = null;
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
                else if (!"package".equals(lm.group(2))) {
                    locType = lm.group(3).trim();
                    locKind = lm.group(2);
                }
            }
        }
        if (symName == null) return null;
        int open = symName.indexOf('(');
        String name = open < 0 ? symName : symName.substring(0, open).trim();
        String arguments = open < 0 ? "" : symName.substring(open + 1);
        String type = locType == null ? null : Text.stripGenerics(locType).trim();
        String msg = "cannot find symbol: " + symKind + " " + symName + (type == null ? "" : " in " + type);
        return new Problem("symbol:" + symKind, type, locKind, name, where, msg, -1, null, List.of(), arguments);
    }

    private static Workspace.BuildState buildOf(Workspace ws, String file) {
        if (file == null) return null;
        try {
            return ws.buildOf(Path.of(osPath(file)));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** A source file path as a compiler printed it, in the form of this system: Maven on Windows prints /C:/x/Foo.java. */
    static String osPath(String printed) {
        String f = printed.startsWith("file:") ? printed.replaceFirst("^file:/*", "/") : printed;
        if (f.matches("^/[A-Za-z]:[\\\\/].*")) f = f.substring(1);
        return f;
    }

    /**
     * The failing source file, if it can be read: an absolute path, a path relative to the workspace or one of its
     * builds (javac run in a module), or a bare file name that only one project source file has. Only files inside the
     * workspace or its builds, checked by the path before the file system is touched: the path comes from text the
     * agent passed (on Windows a \\\\host\\share path would make the JVM contact that host).
     */
    static Path sourceFile(Workspace ws, String printed) {
        List<Path> roots = new ArrayList<>();
        roots.add(ws.dir().toAbsolutePath().normalize());
        for (Workspace.BuildState b : ws.builds()) roots.add(b.root.dir().toAbsolutePath().normalize());
        Set<Path> found = candidates(ws, roots, printed);
        if (found.size() != 1) return null; // two files with that name or path: which one failed is unknown
        Path f = found.iterator().next();
        if (roots.stream().anyMatch(r -> f.startsWith(r) && NetworkPaths.leadsAway(f, r))) return null;
        try {
            if (!f.toString().endsWith(".java") || !Files.isRegularFile(f) || Files.size(f) > MAX_SOURCE_BYTES) return null;
            Path real = f.toRealPath();
            for (Path r : roots) {
                try {
                    if (real.startsWith(r.toRealPath())) return real;
                } catch (IOException e) {
                    // a build directory that is gone: the other roots may still hold the file
                }
            }
        } catch (IOException | RuntimeException e) {
            // unreadable: no evidence from this file
        }
        return null;
    }

    /** The files in the workspace that the printed path can mean; one that leads elsewhere is not opened, not even looked at. */
    static Set<Path> candidates(Workspace ws, List<Path> roots, String printed) {
        Path p;
        try {
            if (printed == null) return Set.of();
            p = Path.of(osPath(printed));
        } catch (InvalidPathException e) {
            return Set.of();
        }
        Set<Path> found = new LinkedHashSet<>();
        if (p.isAbsolute()) {
            Path n = p.normalize();
            if (roots.stream().anyMatch(n::startsWith)) found.add(n);
        } else if (p.getNameCount() > 1) {
            for (Path r : roots) {
                Path f = r.resolve(p).normalize();
                if (f.startsWith(r) && !NetworkPaths.leadsAway(f, r) && Files.isRegularFile(f)) found.add(f);
            }
        } else {
            String name = p.getFileName().toString();
            for (ProjectClasses.SourceFile s : ws.projectClasses().find(name.replaceFirst("\\.java$", ""))) {
                if (s.file().getFileName().toString().equals(name)) found.add(s.file().toAbsolutePath().normalize());
            }
        }
        return found;
    }

    private static void add(Map<String, Problem> out, Problem p) {
        out.putIfAbsent(p.kind() + "|" + p.type() + "|" + p.name() + "|" + p.argCount(), p);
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

    static String explain(Resolver rs, Workspace ws, TypeChoice types, Problem p, Style st) throws IOException {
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
            ws.rescanSources();
            List<ProjectClasses.SourceFile> own = ws.projectClasses().find(p.type());
            String s;
            if (own.isEmpty()) {
                s = p.type() + " is not a class from the dependencies or the JDK (probably project code); jnav covers only dependencies.\n";
            } else if (Lookup.onlyJava(own)) {
                s = p.type() + " is a class of this project; read its source file:" + Lookup.projectFiles(ws, own);
            } else {
                s = p.type() + " is not in the dependencies or the JDK, but the project itself has a source file with this name; read it:"
                        + Lookup.projectFiles(ws, own);
            }
            if (kind.startsWith("symbol:variable") && Character.isUpperCase(p.name().charAt(0))) s += explainClass(rs, ws, p.name(), st);
            return s;
        }
        ClassRef ref = rs.ref(classes.get(0));
        String assumed = "";
        if (classes.size() > 1 && p.name() != null) {
            TypeChoice.Choice choice = types.choose(p, classes);
            if (choice.chosen() == null) return types.ambiguous(p, choice, st);
            ref = choice.chosen();
            assumed = "Assumed " + ref.javaName() + ": " + choice.reason() + "; other classes are named '"
                    + Text.lastSegment(p.type()) + "' too.\n";
        }
        ClassModel cm = ClassModel.read(ref);
        String head = ref.javaName() + " (" + rs.where(ref) + ")";

        if (kind.equals("abstract")) return assumed + abstractMethods(rs, cm, head);

        Resolver.MemberMatch mm = rs.findMember(ref, p.name());
        if (mm != null && !mm.methods().isEmpty()) return assumed + overloads(rs, ref, head, mm, p, st);
        if (mm != null && mm.field() != null) {
            return assumed + "Field exists: " + rs.fieldLine(mm.declaring(), mm.field()) + " (in " + mm.declaring().ref.javaName()
                    + "). Check visibility and static/instance access.\n";
        }
        return assumed + noSuchMember(rs, cm, head, p, st) + offeredByArguments(rs, ref, p.arguments(), st);
    }

    /**
     * What the library types passed to a missing method can do. When a library drops a static helper, its work usually
     * moves into these types: {@code ModelOptionsUtils.merge(options, ...)} of Spring AI 1 is {@code options.mutate()} in 2.
     * Types that are unknown, ambiguous or only hold data are skipped; empty if none is left.
     */
    private static String offeredByArguments(Resolver rs, ClassRef failing, String arguments, Style st) throws IOException {
        Map<String, List<String>> offered = new LinkedHashMap<>();
        Matcher m = TYPE_NAME.matcher(arguments);
        while (m.find() && offered.size() < MAX_ARGUMENT_TYPES) {
            List<String> classes = rs.findClasses(m.group(), false);
            if (classes.isEmpty() || classes.size() > 1 && !Lookup.clearlyBest(classes)) continue;
            ClassRef ref = rs.ref(classes.get(0));
            if (ref.container().isJdk() || ref.binaryName().equals(failing.binaryName())) continue;
            List<String> names = new ArrayList<>(Lookup.methodNames(rs, ClassModel.read(ref)));
            names.removeIf(n -> PLAIN_METHOD.matcher(n).matches());
            if (!names.isEmpty()) offered.put(ref.javaName(), names);
        }
        if (offered.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("Methods of the types in the call (without getters and setters), in case one replaces it:\n");
        offered.forEach((type, names) -> sb.append("  ").append(type).append(": ")
                .append(String.join(", ", names.subList(0, Math.min(MAX_OFFERED_METHODS, names.size()))))
                .append(names.size() > MAX_OFFERED_METHODS ? ", ... and " + (names.size() - MAX_OFFERED_METHODS) + " more" : "").append('\n'));
        sb.append("Details: ").append(st.lookup(offered.keySet().iterator().next())).append('\n');
        return sb.toString();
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

    private static String noSuchMember(Resolver rs, ClassModel cm, String head, Problem p, Style st) throws IOException {
        return head + " has no member '" + p.name() + "', neither declared nor inherited.\n"
                + LibraryVersions.elsewhere(rs, cm.ref, p.name(), null)
                + SimilarMembers.describe(rs, cm, p.name(), CallArguments.split(p.arguments()))
                + "All members: " + st.lookup(cm.ref.javaName()) + '\n';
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
            if (classes.size() > 8) sb.append("  ... and ").append(classes.size() - 8).append(" more classes named '").append(name).append("'\n");
            ClassRef first = rs.ref(classes.get(0));
            String unavailable = rs.unavailable(rs.since(first));
            if (unavailable != null) {
                sb.append("WARNING: ").append(first.javaName()).append(" appeared in Java ").append(rs.since(first)).append(" and is ")
                        .append(unavailable).append(". An import will not fix the error: use an API that exists in that Java release.\n");
            }
            sb.append("Details: ").append(st.lookup(rs.ref(classes.get(0)).javaName())).append('\n');
            return sb.toString();
        }
        ws.rescanSources();
        List<ProjectClasses.SourceFile> own = ws.projectClasses().find(name);
        if (!own.isEmpty()) {
            StringBuilder sb = new StringBuilder(Lookup.onlyJava(own) ? "A class of this project (not a library):\n"
                    : "The project itself has a source file with this name (in Kotlin, Scala and Groovy its classes may have other names):\n");
            own.stream().filter(ProjectClasses.SourceFile::isJava).map(ProjectClasses.SourceFile::name).filter(Objects::nonNull).distinct().limit(5)
                    .forEach(n -> sb.append("  import ").append(n).append(";\n"));
            sb.append("Source:").append(Lookup.projectFiles(ws, own));
            sb.append("If it is in another module, check that this module depends on it.\n");
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder("No class '" + name + "'" + NOT_ON_CLASSPATH + ".\n");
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
            if (hits.size() > 5) sb.append("  ... and ").append(hits.size() - 5).append(" more jars\n");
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
        ws.rescanSources();
        Path own = ws.projectClasses().folderOf(pkg);
        StringBuilder sb = new StringBuilder(own == null ? "" : "The project itself has code in package " + pkg + " ("
                + Lookup.pathInWorkspace(ws, own) + "). If the class is there, make the failing module depend on that module. Otherwise:\n");
        sb.append("No package " + pkg + NOT_ON_CLASSPATH + ": no dependency has it. "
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
