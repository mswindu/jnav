package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Methods as lines of an answer. An overload that only lacks the last parameters of a longer one is mentioned in the line
 * of the longer one: Kotlin compiles default parameter values to such overloads, 40 of them for one method of LiveKit.
 */
final class Overloads {
    /** A longer line is an exception: 45 among the methods of 68,000 public classes, one of them of 7,800 characters. */
    private static final int MAX_LINE_CHARS = 1_000;
    /** Parameters shown of a line that is too long. */
    private static final int FEW_PARAMETERS_CHARS = 300;

    /**
     * One line.
     *
     * @param shortened the line with only its first parameters if it is very long, otherwise the same as {@code text}
     * @param count     how many overloads it stands for
     */
    record Line(Resolver.Method method, String text, String shortened, int count) {}

    /** What must be equal for one overload to be a shorter form of another. */
    private record Form(ClassModel owner, String head, List<String> params, String tail, String sinceMark) {
        boolean isShorterFormOf(Form longer) {
            // nobody finds Message() in the line of a constructor with 126 parameters
            if (longer.isLong() && !isLong()) return false;
            return params.size() < longer.params.size() && owner == longer.owner && head.equals(longer.head) && tail.equals(longer.tail)
                    && sinceMark.equals(longer.sinceMark) && params.equals(longer.params.subList(0, params.size()));
        }

        boolean isLong() {
            return params.stream().mapToInt(p -> p.length() + 2).sum() > MAX_LINE_CHARS;
        }

        Line line(Resolver.Method m, String mark, int count) {
            String end = tail + mark + sinceMark;
            String text = head + "(" + String.join(", ", params) + ")" + end;
            return new Line(m, text, isLong() ? head + "(" + firstParameters() + ")" + end : text, count);
        }

        private String firstParameters() {
            int shown = 0;
            for (int chars = 0; chars + params.get(shown).length() <= FEW_PARAMETERS_CHARS; shown++) chars += params.get(shown).length() + 2;
            int more = params.size() - shown;
            return (shown == 0 ? "... " : String.join(", ", params.subList(0, shown)) + ", ... ") + more + (shown == 0 ? "" : " more")
                    + (more == 1 ? " parameter" : " parameters");
        }
    }

    private Overloads() {}

    /** A line for each method. */
    static List<Line> each(Resolver rs, List<Resolver.Method> methods) {
        List<Line> out = new ArrayList<>();
        for (Resolver.Method m : methods) out.add(form(rs, m).line(m, "", 1));
        return out;
    }

    /** Lines in the order of the methods; a line with shorter forms stands where the first of them was. */
    static List<Line> folded(Resolver rs, List<Resolver.Method> methods) {
        Map<Resolver.Method, Form> forms = new LinkedHashMap<>();
        for (Resolver.Method m : methods) forms.put(m, form(rs, m));
        Map<Resolver.Method, List<Resolver.Method>> byLongest = new LinkedHashMap<>();
        for (Resolver.Method m : methods) {
            // the longest one is nobody's shorter form, so it has a line of its own
            Resolver.Method longest = m;
            for (Resolver.Method other : methods) {
                if (forms.get(m).isShorterFormOf(forms.get(other))
                        && forms.get(other).params.size() > forms.get(longest).params.size()) longest = other;
            }
            byLongest.computeIfAbsent(longest, k -> new ArrayList<>()).add(m);
        }
        List<Line> out = new ArrayList<>();
        byLongest.forEach((m, withShorter) -> {
            TreeSet<Integer> missing = new TreeSet<>();
            for (Resolver.Method s : withShorter) if (s != m) missing.add(forms.get(m).params.size() - forms.get(s).params.size());
            String mark = missing.isEmpty() ? "" : "   [also without the last " + parameters(missing) + "]";
            out.add(forms.get(m).line(m, mark, withShorter.size()));
        });
        return out;
    }

    private static Form form(Resolver rs, Resolver.Method m) {
        ClassModel.Signature s = m.owner().signature(m.node());
        return new Form(m.owner(), s.head(), s.params(), s.tail(), rs.sinceMark(rs.since(m.owner(), m.node())));
    }

    /** {@code parameter}, {@code 2 parameters}, {@code 1 to 7 parameters} or {@code 1, 3 or 4 parameters}. */
    private static String parameters(TreeSet<Integer> missing) {
        int most = missing.last();
        if (most == 1) return "parameter";
        if (missing.size() == 1) return most + " parameters";
        if (missing.size() > 2 && missing.size() == most) return "1 to " + most + " parameters";
        return missing.headSet(most).stream().map(String::valueOf).collect(Collectors.joining(", ")) + " or " + most + " parameters";
    }
}
