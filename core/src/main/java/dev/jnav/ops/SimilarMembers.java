package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import dev.jnav.util.Text;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What a class offers instead of a member it does not have. Agents rarely mistype a name; they invent one from another
 * library: {@code ObjectMapper.readJson(String, Class)} for {@code readValue}. So besides the spelling the words of the
 * name count, and the argument types of the call if they are known.
 */
final class SimilarMembers {
    private static final int MAX_SIMILAR = 6;
    private static final int MAX_OVERLOADS = 2;
    /** If more methods accept the arguments, the arguments say nothing. */
    private static final int MAX_BY_ARGUMENTS = 6;
    private static final int MAX_NAMES = 40;

    /** Names with a lower score share too little, such as one common word of four. */
    private static final double MIN_SCORE = 0.25;
    /** Of two names with about as many shared words the one that accepts the arguments is meant. */
    private static final double ARGUMENTS_BONUS = 0.2;
    private static final double SYNONYM = 0.7;
    /** {@code parse} and {@code parser}, {@code millis} and {@code milliseconds}. */
    private static final double SAME_STEM = 0.6;
    /** {@code len} and {@code length}: more often by chance than the others. */
    private static final double ABBREVIATION = 0.35;
    private static final double DEPRECATED = 0.6;
    /** {@code MILLISECONDS} for {@code toMilliseconds}. */
    private static final double CONSTANT_FOR_METHOD = 0.3;
    private static final double OPPOSITE = 0.5;

    /** Words that libraries use for the same thing. Only common ones: a wrong hint is worse than none. */
    private static final List<Set<String>> SYNONYMS = List.of(
            Set.of("read", "parse", "deserialize", "decode", "load"),
            Set.of("write", "serialize", "encode", "save", "store", "dump"),
            Set.of("get", "find", "fetch", "retrieve", "lookup", "load"),
            Set.of("add", "put", "append", "insert", "push", "plus", "register"),
            Set.of("remove", "delete", "minus", "subtract", "drop", "evict", "unregister"),
            Set.of("create", "make", "new", "build"),
            Set.of("of", "from"),
            Set.of("has", "contains", "exists", "present", "includes"),
            Set.of("map", "convert", "transform"),
            Set.of("filter", "where"),
            Set.of("first", "front", "head"), Set.of("last", "back", "tail"),
            Set.of("start", "begin", "prefix"), Set.of("end", "finish", "suffix"),
            Set.of("url", "uri"), Set.of("text", "string"), Set.of("folder", "directory"), Set.of("body", "content", "payload"),
            Set.of("size", "length", "count"), Set.of("error", "exception", "failure"), Set.of("ok", "okay", "success"));
    /** Pairs of words that make two names opposites, however much else they share. */
    private static final List<List<String>> OPPOSITES = List.of(List.of("read", "write"), List.of("add", "remove"), List.of("get", "set"),
            List.of("first", "last"), List.of("start", "end"), List.of("min", "max"), List.of("before", "after"), List.of("left", "right"),
            List.of("to", "from"), List.of("open", "close"), List.of("enable", "disable"));

    /** Words that only join others: {@code toSnakeCase} and {@code toLowerCase} have little in common. */
    private static final Set<String> JOINING = Set.of("to", "from", "of", "as", "with", "by", "for", "in", "on", "and", "or", "is", "if");
    private static final double JOINING_WEIGHT = 0.2;

    /** {@code accepts}: an overload accepts the arguments of the call. */
    private record Candidate(String name, double score, boolean visible, boolean accepts) {}

    private final Resolver rs;
    private final ClassModel cm;
    private final String wanted;
    private final List<String> wantedWords;
    private final CallArguments arguments;
    private final Map<String, List<Resolver.Method>> methods = new LinkedHashMap<>();
    /** Public fields and enum constants as they are shown. */
    private final Map<String, String> fields = new LinkedHashMap<>();
    /** In how many names a word occurs: a rare word says more. */
    private final Map<String, Integer> occurrences = new HashMap<>();

    private SimilarMembers(Resolver rs, ClassModel cm, String wanted, List<String> argumentTypes) {
        this.rs = rs;
        this.cm = cm;
        this.wanted = wanted;
        this.wantedWords = words(wanted);
        this.arguments = argumentTypes == null ? null : new CallArguments(rs, argumentTypes);
        collect();
    }

    /**
     * Text for an answer that the class has no member {@code wanted}: similar members, methods that accept the arguments,
     * or else the names of its methods.
     *
     * @param argumentTypes see {@link CallArguments}; null if the call is not known
     */
    static String describe(Resolver rs, ClassModel cm, String wanted, List<String> argumentTypes) {
        SimilarMembers s = new SimilarMembers(rs, cm, wanted, argumentTypes);
        List<Candidate> similar = wanted.equals("<init>") ? List.of() : s.similar();
        List<String> names = similar.stream().map(Candidate::name).toList();
        String byName = s.lines("Similar members:", names);
        String byArguments = s.lines("Methods that accept these arguments:", s.byArguments(names));
        if (byName.isEmpty() && byArguments.isEmpty()) return s.names();
        // a similar name that cannot be called this way is the weaker hint
        return similar.stream().anyMatch(Candidate::accepts) ? byName + byArguments : byArguments + byName;
    }

    /** All members a caller of the class can use, each overload once in its most specific version. */
    private void collect() {
        Set<String> seen = new HashSet<>();
        for (ClassModel c : rs.hierarchy(cm, 30)) {
            if (c != cm && c.ref.binaryName().equals("java.lang.Object")) continue;
            for (MethodNode m : c.methods(false)) {
                if (ClassModel.isConstructor(m) || m.name.indexOf('-') >= 0) continue; // Kotlin's x-impl cannot be called
                if (c != cm && c.isInterface() && (m.access & Opcodes.ACC_STATIC) != 0) continue; // not inherited
                if (!seen.add(m.name + m.desc.substring(0, m.desc.indexOf(')') + 1))) continue;
                methods.computeIfAbsent(m.name, k -> new ArrayList<>()).add(new Resolver.Method(c, m));
            }
            for (FieldNode f : c.fields(false)) {
                if (c.isInterface() || (f.access & Opcodes.ACC_PUBLIC) != 0) fields.putIfAbsent(f.name, rs.fieldLine(c, f) + in(c));
            }
            for (String e : c.enumConstants()) fields.putIfAbsent(e, "enum constant " + e + in(c));
        }
        // of a name with public overloads the others are not for most callers
        for (List<Resolver.Method> overloads : methods.values()) if (isPublic(overloads)) overloads.removeIf(m -> !isPublic(List.of(m)));
        Set<String> names = new HashSet<>(methods.keySet());
        names.addAll(fields.keySet());
        for (String name : names) for (String w : new HashSet<>(words(name))) occurrences.merge(w, 1, Integer::sum);
    }

    private String in(ClassModel c) {
        return c == cm ? "" : "   [in " + c.ref.javaName() + "]";
    }

    // ---- names ----

    private List<Candidate> similar() {
        List<Candidate> found = new ArrayList<>();
        for (Map.Entry<String, List<Resolver.Method>> e : methods.entrySet()) {
            boolean deprecated = e.getValue().stream().allMatch(m -> ClassModel.isDeprecated(m.node().access, m.node().visibleAnnotations));
            double score = score(e.getKey()) * (deprecated ? DEPRECATED : 1);
            if (score < MIN_SCORE) continue;
            boolean accepts = e.getValue().stream().anyMatch(m -> fit(m) != CallArguments.Fit.NOT);
            found.add(new Candidate(e.getKey(), score + (accepts ? ARGUMENTS_BONUS : 0), isPublic(e.getValue()), accepts));
        }
        for (String f : fields.keySet()) {
            if (arguments != null || methods.containsKey(f)) continue; // the call of a method
            boolean otherStyle = f.equals(f.toUpperCase(Locale.ROOT)) && !wanted.equals(wanted.toUpperCase(Locale.ROOT));
            double score = score(f) * (otherStyle ? CONSTANT_FOR_METHOD : 1);
            if (score >= MIN_SCORE) found.add(new Candidate(f, score, true, false));
        }
        // what only subclasses can call is not for most callers, unless they misspelled just that
        if (found.stream().anyMatch(Candidate::visible)) found.removeIf(c -> !c.visible() && c.score() <= 1 + ARGUMENTS_BONUS);
        found.sort(Comparator.comparingDouble(Candidate::score).reversed());
        // a close spelling may be a coincidence: it does not make the names with shared words worse
        double best = found.isEmpty() ? 0 : Math.min(1, found.get(0).score());
        return found.stream().filter(c -> c.score() >= best / 2).limit(MAX_SIMILAR).toList();
    }

    private static boolean isPublic(List<Resolver.Method> overloads) {
        return overloads.stream().anyMatch(m -> m.owner().isInterface() || (m.node().access & Opcodes.ACC_PUBLIC) != 0);
    }

    /** Above 1 for a name that is spelled almost the same, else up to 1 for shared words; 0 for nothing in common. */
    private double score(String name) {
        List<String> words = words(name);
        double direction = opposite(words) ? OPPOSITE : 1;
        int distance = Text.typos(name, wanted);
        if (distance <= maxDistance() && direction == 1) return 2 - distance / (double) wanted.length();
        if (name.equalsIgnoreCase("get" + wanted) || wanted.equalsIgnoreCase("get" + name)) return 1.9; // a property
        if (wanted.length() >= 4 && startsAtAWord(words)) return direction * 2.0 * wanted.length() / (wanted.length() + name.length());

        double shared = 0;
        double all = 0;
        for (String w : words) all += weight(w);
        for (String w : wantedWords) {
            all += weight(w);
            double best = 0;
            for (String other : words) best = Math.max(best, likeness(w, other) * weight(other));
            shared += best;
        }
        return direction * 2 * shared / all;
    }

    /** {@code filename} in {@code getFileName}. */
    private boolean startsAtAWord(List<String> words) {
        String w = wanted.toLowerCase(Locale.ROOT);
        for (int i = 0; i < words.size(); i++) if (String.join("", words.subList(i, words.size())).startsWith(w)) return true;
        return false;
    }

    /** Short names have many neighbours one edit away (get: set, let, ...). */
    private int maxDistance() {
        int n = wanted.length();
        return n <= 3 ? 0 : Math.max(1, n / 4);
    }

    private double weight(String word) {
        double rarity = Math.log(1 + (methods.size() + fields.size()) / (1.0 + occurrences.getOrDefault(word, 0)));
        return JOINING.contains(word) && wantedWords.size() > 1 ? JOINING_WEIGHT * rarity : rarity;
    }

    private static double likeness(String a, String b) {
        if (a.equals(b) || a.equals(b + "s") || b.equals(a + "s")) return 1;
        for (Set<String> group : SYNONYMS) if (group.contains(a) && group.contains(b)) return SYNONYM;
        String shorter = a.length() < b.length() ? a : b;
        String longer = a.length() < b.length() ? b : a;
        if (shorter.length() < 3 || !longer.startsWith(shorter) || JOINING.contains(shorter)) return 0;
        boolean stem = shorter.length() >= 5 || shorter.length() == 4 && longer.length() <= 7;
        return stem ? SAME_STEM : ABBREVIATION;
    }

    private boolean opposite(List<String> words) {
        for (List<String> pair : OPPOSITES) {
            if (means(wantedWords, pair.get(0)) && means(words, pair.get(1)) && !means(words, pair.get(0))) return true;
            if (means(wantedWords, pair.get(1)) && means(words, pair.get(0)) && !means(words, pair.get(1))) return true;
        }
        return false;
    }

    private static boolean means(List<String> words, String meaning) {
        return words.stream().anyMatch(w -> likeness(w, meaning) >= SYNONYM);
    }

    /** {@code readJSONValue} and {@code READ_JSON_VALUE} as {@code read, json, value}. */
    private static List<String> words(String name) {
        List<String> out = new ArrayList<>();
        for (String w : name.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[_$]+")) {
            if (!w.isEmpty()) out.add(w.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    // ---- arguments ----

    private CallArguments.Fit fit(Resolver.Method m) {
        return arguments == null ? CallArguments.Fit.NOT : arguments.fit(m.node());
    }

    /** Public methods with another name that take what the call passes; empty if they are many. */
    private List<String> byArguments(List<String> similar) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, List<Resolver.Method>> e : methods.entrySet()) {
            if (similar.contains(e.getKey()) || !isPublic(e.getValue())) continue;
            if (e.getValue().stream().anyMatch(m -> fit(m) == CallArguments.Fit.WELL)) out.add(e.getKey());
        }
        return out.size() > MAX_BY_ARGUMENTS ? List.of() : out;
    }

    // ---- text ----

    private String lines(String heading, List<String> names) {
        if (names.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(heading).append('\n');
        for (String name : names) {
            if (!methods.containsKey(name)) {
                sb.append("  ").append(fields.get(name)).append('\n');
                continue;
            }
            List<Resolver.Method> overloads = new ArrayList<>(methods.get(name));
            overloads.sort(Comparator.comparing(this::fit).reversed());
            CallArguments.Fit best = fit(overloads.get(0));
            List<Resolver.Method> shown = overloads.stream().filter(m -> fit(m) == best).limit(MAX_OVERLOADS).toList();
            int more = overloads.size() - shown.size();
            for (int i = 0; i < shown.size(); i++) {
                sb.append("  ").append(rs.methodLine(shown.get(i))).append(in(shown.get(i).owner()));
                if (i == shown.size() - 1 && more > 0) sb.append("   [").append(more).append(more == 1 ? " more overload]" : " more overloads]");
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    /** Public method names; those a library class only inherits from the JDK are well known and left out. */
    private String names() {
        List<String> names = new ArrayList<>();
        methods.forEach((name, overloads) -> {
            boolean fromJdk = overloads.get(0).owner().ref.container().isJdk() && !cm.ref.container().isJdk();
            if (isPublic(overloads) && !fromJdk) names.add(name);
        });
        return list("Enum constants: ", arguments == null ? cm.enumConstants() : List.of()) + list("Its methods: ", names);
    }

    private static String list(String heading, List<String> names) {
        if (names.isEmpty()) return "";
        return heading + String.join(", ", names.subList(0, Math.min(MAX_NAMES, names.size())))
                + (names.size() > MAX_NAMES ? ", ... and " + (names.size() - MAX_NAMES) + " more" : "") + "\n";
    }
}
