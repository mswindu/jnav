package dev.jnav.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Text {
    private static final Pattern QUALIFIED = Pattern.compile("[A-Za-z_][\\w$]*(?:\\.[A-Za-z_][\\w$]*)+");
    private static final Pattern ANNOTATION = Pattern.compile("@[\\w.]+(\\([^)]*\\))?\\s*");

    private Text() {}

    public static int levenshtein(String a, String b) {
        a = a.toLowerCase(Locale.ROOT);
        b = b.toLowerCase(Locale.ROOT);
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }

    /**
     * Shortens qualified type names for display: drops {@code java.lang.} and the given package,
     * and shows nested classes with dots.
     */
    public static String shortenTypes(String s, String currentPackage) {
        if (s == null) return "";
        Matcher m = QUALIFIED.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(shortenOne(m.group(), currentPackage)));
        }
        m.appendTail(sb);
        return sb.toString().replace('$', '.');
    }

    private static String shortenOne(String q, String pkg) {
        for (String prefix : new String[] {"java.lang.", pkg == null || pkg.isEmpty() ? null : pkg + "."}) {
            if (prefix != null && q.startsWith(prefix)) {
                String rest = q.substring(prefix.length());
                if (!rest.contains(".")) return rest;
            }
        }
        return q;
    }

    /** Removes generic arguments: {@code Map<String, List<X>>} becomes {@code Map}. */
    public static String stripGenerics(String s) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') depth++;
            else if (c == '>') depth = Math.max(0, depth - 1);
            else if (depth == 0) sb.append(c);
        }
        return sb.toString();
    }

    public static String stripAnnotations(String s) {
        return ANNOTATION.matcher(s).replaceAll("");
    }

    /** Splits at separators that are not nested inside {@code <>}, {@code ()} or {@code []}. */
    public static List<String> splitTopLevel(String s, char sep) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<' || c == '(' || c == '[') depth++;
            else if (c == '>' || c == ')' || c == ']') depth--;
            else if (c == sep && depth == 0) {
                out.add(s.substring(start, i).trim());
                start = i + 1;
            }
        }
        String last = s.substring(start).trim();
        if (!last.isEmpty() || !out.isEmpty()) out.add(last);
        return out;
    }

    /** Last segment of a dotted or binary name: {@code a.b.Outer$Inner} gives {@code Inner}. */
    public static String lastSegment(String s) {
        int i = Math.max(s.lastIndexOf('.'), s.lastIndexOf('$'));
        return s.substring(i + 1);
    }

    public static String[] lines(String text) {
        return text.split("\r?\n", -1);
    }

    public static String slice(String[] lines, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(1, from); i <= Math.min(lines.length, to); i++) {
            sb.append(lines[i - 1]).append('\n');
        }
        return sb.toString();
    }

    public static String numbered(String[] lines, int from, int to) {
        StringBuilder sb = new StringBuilder();
        int width = String.valueOf(Math.max(1, to)).length();
        for (int i = Math.max(1, from); i <= Math.min(lines.length, to); i++) {
            sb.append(String.format("%" + width + "d| ", i)).append(lines[i - 1]).append('\n');
        }
        return sb.toString();
    }

    public static String oneLine(String s, int max) {
        if (s == null) return "";
        String r = s.replaceAll("\\s+", " ").trim();
        return r.length() > max ? r.substring(0, max) + "..." : r;
    }
}
