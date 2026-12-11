package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassRef;
import dev.jnav.util.Deadline;
import dev.jnav.util.Text;
import dev.jnav.workspace.Workspace;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which class a compiler error means when it names the type by its simple name, as javac and Gradle print it
 * ({@code location: interface Builder}): a real classpath has thousands of classes named Builder, and stating facts
 * about the wrong one ("has no member baseUrl") misleads the agent. The evidence: what kind of type javac says it is,
 * the method the code calls and the overloads javac tried, the classes that the failing code and its imports name,
 * and members with a similar name. When it does not single out one class, the answer says the name is ambiguous.
 * One per answer: the errors in it share the time budget and the classes read.
 */
final class TypeChoice {
    /** Candidates whose supertypes are read for an inherited method; more would cost seconds on a large classpath. */
    private static final int MAX_INHERITED = 300;
    /** For all errors of one answer together: each may read thousands of classes, and MCP clients wait ~60 s. */
    private static final Duration BUDGET = Duration.ofSeconds(8);
    private static final int MAX_STATEMENT_LINES = 10;
    private static final int SHOWN = 5;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][\\w$]*");
    private static final Pattern IMPORT = Pattern.compile("^\\s*import\\s+(?:static\\s+)?([\\w.$]+(?:\\.\\*)?)\\s*;", Pattern.MULTILINE);

    /**
     * @param chosen    the class the error means, or null if the evidence does not single one out
     * @param reason    why it was chosen (null if not)
     * @param remaining the classes still possible, best first, each with what speaks for it (null: nothing); empty when
     *                  they are too many to list
     * @param total     how many classes have this name
     * @param outOfTime the budget ran out before the evidence was read
     */
    record Choice(ClassRef chosen, String reason, Map<String, String> remaining, int total, boolean outOfTime) {}

    /** What the failing code says about one candidate: {@link #IMPORTED}, {@link #USED} or nothing (0). */
    private record Evidence(int score, String why) {
        static final int IMPORTED = 2;
        static final int USED = 1;
        static final Evidence NONE = new Evidence(0, null);
    }

    private final Resolver rs;
    private final Workspace ws;
    private final long deadline;
    /** Declarations of the classes read so far: the errors of one answer often name the same type. */
    private final Map<String, ClassModel> declarations = new HashMap<>();

    TypeChoice(Resolver rs, Workspace ws) {
        this.rs = rs;
        this.ws = ws;
        this.deadline = System.nanoTime() + Deadline.atMost(BUDGET).toNanos();
    }

    /** @param classes binary names of the classes with the problem's type name, best first; two or more */
    Choice choose(ExplainError.Problem p, List<String> classes) {
        Code code = Code.of(ws, p);
        Map<String, Evidence> named = new HashMap<>();
        for (String b : classes) named.put(b, code.evidence(b));
        List<String> left = new ArrayList<>(classes);
        // the classes the code names first: the walk through supertypes reads only the first ones
        left.sort(Comparator.comparingInt((String b) -> -named.get(b).score()));
        boolean method = p.kind().equals("apply") || p.kind().equals("abstract");
        Map<String, String> notes = new HashMap<>();
        Narrowing n = new Narrowing(left);
        try {
            n.by(b -> javacKind(b, p.typeKind()), b -> "it is the only " + p.typeKind() + " named '" + simple(p) + "'");
            if (method) byMethod(n, p, notes);
            n.by(b -> named.get(b).score(), b -> named.get(b).why());
            if (!method) bySimilarMember(n, p, notes);
        } catch (OutOfTime e) {
            // an import that singles out a class decides even when the rest could not be read
            List<String> imported = left.stream().filter(b -> named.get(b).score() == Evidence.IMPORTED).toList();
            if (imported.size() == 1) return new Choice(rs.ref(imported.get(0)), named.get(imported.get(0)).why(), Map.of(), classes.size(), false);
            return new Choice(null, null, Map.of(), classes.size(), true);
        }
        // internal and shaded classes only break a tie: a method javac found in one must not be denied
        n.by(b -> Resolver.penalty(b) < 5 ? 1 : 0, b -> "the other classes named '" + simple(p) + "' are internal or shaded");
        if (left.size() == 1) return new Choice(rs.ref(left.get(0)), n.reason, Map.of(), classes.size(), false);
        // without anything that speaks for them, a few of thousands of Builders would be noise
        boolean anySaid = left.stream().anyMatch(b -> notes.containsKey(b) || named.get(b).why() != null);
        if (!anySaid && left.size() > SHOWN) return new Choice(null, null, Map.of(), classes.size(), false);
        // libraries before the JDK: an error about a type of the JDK names it less often by a simple name alone
        left.sort(Comparator.comparingInt((String b) -> rs.ref(b).container().isJdk() ? 1 : 0));
        Map<String, String> remaining = new LinkedHashMap<>();
        for (String b : left.subList(0, Math.min(SHOWN, left.size()))) remaining.put(b, notes.getOrDefault(b, named.get(b).why()));
        return new Choice(null, null, remaining, classes.size(), false);
    }

    /** The answer when {@link #choose} did not single out a class. */
    String ambiguous(ExplainError.Problem p, Choice c, Style st) {
        String name = simple(p);
        StringBuilder sb = new StringBuilder("'" + name + "' matches " + c.total() + " classes on the classpath and "
                + (c.outOfTime() ? "finding the one the error means took too long.\n" : "the error does not say which.\n"));
        if (!c.remaining().isEmpty()) {
            sb.append("Possible:\n");
            for (Map.Entry<String, String> e : c.remaining().entrySet()) {
                ClassRef r = rs.ref(e.getKey());
                sb.append("  ").append(r.javaName()).append("   // ").append(rs.where(r));
                if (e.getValue() != null) sb.append("; ").append(e.getValue());
                sb.append('\n');
            }
        }
        sb.append("Next: look it up with the class your code gets it from, e.g. ").append(st.lookup("<OuterClass>." + name)).append('\n');
        return sb.toString();
    }

    /**
     * The candidates that have the called method; then those whose overloads javac listed as tried. Not by the
     * constructor's existence: every class has one.
     */
    private void byMethod(Narrowing n, ExplainError.Problem p, Map<String, String> notes) {
        if (!p.name().equals("<init>")) {
            Set<String> has = declaring(n.left, p.name());
            boolean capped = false;
            if (has.isEmpty()) {
                has = inheriting(n.left, p.name());
                capped = n.left.size() > MAX_INHERITED;
            }
            String why = capped
                    ? "it inherits a method '" + p.name() + "' (only the first " + MAX_INHERITED + " classes named '" + simple(p) + "' were read)"
                    : "it is the only class named '" + simple(p) + "' with a method '" + p.name() + "'";
            Set<String> with = has;
            n.by(b -> with.contains(b) ? 1 : 0, b -> why);
            for (String b : with) notes.put(b, "has " + p.name());
        }
        if (p.tried().isEmpty() || n.left.size() > MAX_INHERITED) return;
        Map<String, Integer> tried = new HashMap<>();
        for (String b : n.left) tried.put(b, triedOverloads(b, p));
        String what = p.name().equals("<init>") ? "its constructors" : "its overloads of " + p.name();
        n.by(tried::get, b -> what + " are those javac tried");
    }

    /** For "cannot find symbol": the candidates with a member whose name differs from the missing one by a typo. */
    private void bySimilarMember(Narrowing n, ExplainError.Problem p, Map<String, String> notes) {
        Map<String, String> closest = closestMembers(n.left, p.name());
        String wanted = p.name().toLowerCase(Locale.ROOT);
        int limit = similarityLimit(p.name());
        n.by(b -> closest.containsKey(b) ? limit + 1 - Text.levenshtein(closest.get(b).toLowerCase(Locale.ROOT), wanted) : 0,
                b -> closest.get(b).equals(p.name())
                        ? "it is the only class named '" + simple(p) + "' with a member '" + p.name() + "'"
                        : "it has a member similar to '" + p.name() + "'");
        for (Map.Entry<String, String> e : closest.entrySet()) notes.put(e.getKey(), "has " + e.getValue());
    }

    /** 1 if the class is the kind of type javac says (interface, class, ...), else 0; 0 for all when javac did not say. */
    private int javacKind(String bin, String kind) {
        if (kind == null) return 0;
        checkTime();
        try {
            return declarations(bin).kind().equals(kind) ? 1 : 0;
        } catch (IOException | RuntimeException e) {
            return 0; // an unreadable class file is no evidence for or against this class
        }
    }

    /** The candidates that declare a method with this name themselves: reads only declarations, so all can be read. */
    private Set<String> declaring(List<String> candidates, String name) {
        Set<String> out = new LinkedHashSet<>();
        for (String b : candidates) {
            checkTime();
            try {
                if (!declarations(b).methodsNamed(name).isEmpty()) out.add(b);
            } catch (IOException | RuntimeException e) {
                // an unreadable class file is no evidence for or against this class
            }
        }
        return out;
    }

    /** The first candidates that inherit a method with this name: walking supertypes costs more, so not for all. */
    private Set<String> inheriting(List<String> candidates, String name) {
        Set<String> out = new LinkedHashSet<>();
        for (String b : candidates.subList(0, Math.min(MAX_INHERITED, candidates.size()))) {
            checkTime();
            try {
                Resolver.MemberMatch mm = rs.findMember(rs.ref(b), name);
                if (mm != null && !mm.methods().isEmpty()) out.add(b);
            } catch (IOException | RuntimeException e) {
                // an unreadable class file is no evidence for or against this class
            }
        }
        return out;
    }

    /** How many of the overloads javac listed as tried the class has, by simple parameter types. */
    private int triedOverloads(String bin, ExplainError.Problem p) {
        checkTime();
        try {
            Resolver.MemberMatch mm = rs.findMember(rs.ref(bin), p.name());
            if (mm == null) return 0;
            int n = 0;
            for (List<String> params : p.tried()) if (!Resolver.filterByParams(mm.methods(), params).isEmpty()) n++;
            return n;
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /**
     * For each candidate whose own members include one close to {@code name}, that member. Own members only: inherited
     * ones (Object's toString, ...) are shared by all candidates and say nothing about which one is meant.
     */
    private Map<String, String> closestMembers(List<String> candidates, String name) {
        String wanted = name.toLowerCase(Locale.ROOT);
        int limit = similarityLimit(name);
        Map<String, String> out = new HashMap<>();
        for (String b : candidates) {
            checkTime();
            ClassModel c;
            try {
                c = declarations(b);
            } catch (IOException | RuntimeException e) {
                continue; // an unreadable class file is no evidence for or against this class
            }
            Set<String> names = new LinkedHashSet<>();
            for (MethodNode m : c.methods(false)) if (!ClassModel.isConstructor(m)) names.add(m.name);
            for (FieldNode f : c.fields(false)) names.add(f.name);
            int best = limit + 1;
            for (String member : names) {
                // a substring is no evidence: "uri" is in "baseUri", and every Builder has "build"
                int d = Text.levenshtein(member.toLowerCase(Locale.ROOT), wanted);
                if (d < best) {
                    best = d;
                    out.put(b, member);
                }
            }
        }
        return out;
    }

    /** Short names have many neighbours one edit away (get: set, let, ...): for them only the name itself counts. */
    private static int similarityLimit(String name) {
        return name.length() <= 3 ? 0 : name.length() <= 4 ? 1 : 2;
    }

    private ClassModel declarations(String bin) throws IOException {
        ClassModel c = declarations.get(bin);
        if (c == null) {
            c = ClassModel.readLight(rs.ref(bin));
            declarations.put(bin, c);
        }
        return c;
    }

    private void checkTime() {
        if (System.nanoTime() > deadline) throw new OutOfTime();
    }

    private static String simple(ExplainError.Problem p) {
        return Text.lastSegment(p.type());
    }

    /** Ends the search when the budget is spent: control flow, not an error, hence without a stack trace. */
    private static final class OutOfTime extends RuntimeException {
        OutOfTime() {
            super(null, null, false, false);
        }
    }

    /** The candidates still possible, narrowed step by step, and why the last step that left out some did so. */
    private static final class Narrowing {
        final List<String> left;
        String reason;

        Narrowing(List<String> left) {
            this.left = left;
        }

        /**
         * Keeps the candidates with the best score. A score of 0 for all is no evidence: nothing is left out.
         *
         * @param why the reason when this leaves out some
         */
        void by(ToIntFunction<String> score, Function<String, String> why) {
            int best = 0;
            for (String b : left) best = Math.max(best, score.applyAsInt(b));
            if (best == 0) return;
            int before = left.size();
            int max = best;
            left.removeIf(b -> score.applyAsInt(b) < max);
            if (left.size() < before) reason = why.apply(left.get(0));
        }
    }

    /**
     * What the failing code names: identifiers of the statement (the source line javac prints under the error, and
     * the lines of the statement when the file can be read) and the imports of the file.
     */
    private record Code(String fileName, List<String> imports, Set<String> fileIds, Set<String> statementIds) {
        static Code of(Workspace ws, ExplainError.Problem p) {
            Set<String> statement = new HashSet<>();
            if (p.code() != null) statement.addAll(identifiers(p.code()));
            Path file = ExplainError.sourceFile(ws, p.file());
            if (file == null) return new Code(null, List.of(), Set.of(), statement);
            String text;
            try {
                text = Text.decode(Files.readAllBytes(file));
            } catch (IOException e) {
                return new Code(null, List.of(), Set.of(), statement);
            }
            List<String> imports = new ArrayList<>();
            Matcher m = IMPORT.matcher(text);
            while (m.find()) imports.add(m.group(1));
            String[] lines = Text.lines(text);
            int line = p.line() - 1;
            if (line >= 0 && line < lines.length) {
                int start = line;
                while (start > 0 && line - start < MAX_STATEMENT_LINES && !endsStatement(lines[start - 1])) start--;
                for (int i = start; i <= line; i++) statement.addAll(identifiers(lines[i]));
            }
            return new Code(file.getFileName().toString(), imports, identifiers(text), statement);
        }

        private static boolean endsStatement(String line) {
            String t = line.strip();
            return t.endsWith(";") || t.endsWith("{") || t.endsWith("}");
        }

        private static Set<String> identifiers(String s) {
            Set<String> out = new HashSet<>();
            Matcher m = IDENTIFIER.matcher(s);
            while (m.find()) out.add(m.group());
            return out;
        }

        /**
         * The file imports the class or its top-level class, or the failing statement names an outer class of it.
         * Package and java.lang visibility is not evidence: they make top-level classes visible, never nested ones
         * such as Thread.Builder.
         */
        Evidence evidence(String bin) {
            int dollar = bin.indexOf('$');
            String top = dollar < 0 ? bin : bin.substring(0, dollar);
            String topSimple = Text.lastSegment(top);
            String pkg = top.contains(".") ? top.substring(0, top.lastIndexOf('.')) : "";
            for (String i : imports) {
                if (i.equals(top) || i.startsWith(top + ".") || i.equals(pkg + ".*") && fileIds.contains(topSimple)) {
                    return new Evidence(Evidence.IMPORTED, topSimple + " is imported in " + fileName);
                }
            }
            if (dollar < 0) return Evidence.NONE;
            String[] outers = bin.substring(top.lastIndexOf('.') + 1).split("\\$");
            for (int k = 0; k < outers.length - 1; k++) {
                if (statementIds.contains(outers[k])) return new Evidence(Evidence.USED, outers[k] + " is used in the failing code");
            }
            return Evidence.NONE;
        }
    }
}
