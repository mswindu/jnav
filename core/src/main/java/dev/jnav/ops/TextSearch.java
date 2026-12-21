package dev.jnav.ops;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Lines of a file that contain a text, in any case. Plain text and no regular expression: code is full of dots and
 * brackets, and an expression can run for minutes. What agents are used to write for grep is understood nevertheless: {@code a|b} and
 * {@code a\|b} (either), {@code a.*b} (both, in this order), {@code \(} and {@code \b}.
 */
final class TextSearch {
    /** Lines shown before and after a match, if there is room. */
    private static final int NEIGHBOURS = 2;
    /** Of a longer line only a part is shown. */
    private static final int MAX_LINE_CHARS = 300;

    private final String text;
    /** Each a list of parts that follow one another in a line. */
    private final List<List<String>> alternatives = new ArrayList<>();

    /**
     * @param text number of matching lines and those shown
     * @param more matching lines that are not shown, the first of them is {@code next}
     */
    record Found(int count, String text, int more, int next) {}

    /** Null if there is nothing to search for. */
    static TextSearch of(String text) {
        return text == null || text.isBlank() ? null : new TextSearch(text);
    }

    private TextSearch(String text) {
        this.text = text;
        for (String a : text.toLowerCase(Locale.ROOT).split("\\\\?\\|")) {
            String plain = a.replace("\\b", "").replaceFirst("^\\^", "");
            List<String> parts = new ArrayList<>();
            for (String p : plain.split("\\.\\*")) {
                if (!p.isEmpty()) parts.add(p.replaceAll("\\\\(\\W)", "$1"));
            }
            if (!String.join("", parts).isBlank()) alternatives.add(parts);
        }
    }

    /** As it was asked for, in quotes. */
    String quoted() {
        return '"' + text + '"';
    }

    String text() {
        return text;
    }

    /** Matches in the lines {@code from..to}; their neighbours may lie outside. */
    Found in(String[] lines, int from, int to, int maxChars) {
        // the text as it is comes first: "a || b" is Java and not three alternatives
        int[] matches = matches(lines, from, to, List.of(List.of(text.toLowerCase(Locale.ROOT))));
        if (matches.length == 0) matches = matches(lines, from, to, alternatives);
        if (matches.length == 0) return new Found(0, "", 0, 0);

        String all = withNeighbours(lines, matches);
        if (all.length() <= maxChars) return new Found(matches.length, all, 0, 0);
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (int m : matches) {
            String line = line(lines, m, to);
            if (shown > 0 && sb.length() + line.length() > maxChars) break;
            sb.append(line);
            shown++;
        }
        int more = matches.length - shown;
        return new Found(matches.length, sb.toString(), more, more == 0 ? 0 : matches[shown]);
    }

    private static int[] matches(String[] lines, int from, int to, List<List<String>> alternatives) {
        int[] out = new int[to - from + 1];
        int n = 0;
        for (int i = from; i <= to; i++) if (position(lines[i - 1], alternatives) >= 0) out[n++] = i;
        return Arrays.copyOf(out, n);
    }

    /** Where the first alternative that matches starts, or -1. */
    private static int position(String line, List<List<String>> alternatives) {
        String l = line.toLowerCase(Locale.ROOT);
        for (List<String> parts : alternatives) {
            int start = -1;
            int at = 0;
            for (String p : parts) {
                at = l.indexOf(p, at);
                if (at < 0) break;
                if (start < 0) start = at;
                at += p.length();
            }
            if (at >= 0) return start;
        }
        return -1;
    }

    private String withNeighbours(String[] lines, int[] matches) {
        StringBuilder sb = new StringBuilder();
        int width = Math.min(lines.length, matches[matches.length - 1] + NEIGHBOURS);
        int last = 0;
        for (int m : matches) {
            int first = Math.max(last + 1, m - NEIGHBOURS);
            if (last > 0 && first > last + 1) sb.append("...\n");
            last = Math.min(lines.length, m + NEIGHBOURS);
            for (int i = first; i <= last; i++) sb.append(line(lines, i, width));
        }
        return sb.toString();
    }

    /** @param widest the longest line number in the answer */
    private String line(String[] lines, int number, int widest) {
        String line = lines[number - 1];
        String prefix = String.format("%" + String.valueOf(widest).length() + "d| ", number);
        if (line.length() <= MAX_LINE_CHARS) return prefix + line + "\n";
        int at = position(line, List.of(List.of(text.toLowerCase(Locale.ROOT))));
        if (at < 0) at = Math.max(0, position(line, alternatives));
        int start = Math.max(0, Math.min(at, line.length()) - MAX_LINE_CHARS / 3);
        int end = Math.min(line.length(), start + MAX_LINE_CHARS);
        return prefix + (start > 0 ? "..." : "") + line.substring(start, end) + (end < line.length() ? "..." : "")
                + "  (line " + number + " has " + line.length() + " characters)\n";
    }
}
