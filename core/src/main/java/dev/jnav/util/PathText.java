package dev.jnav.util;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Paths inside free text (settings values, messages): replacing a directory by another one. */
public final class PathText {
    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");

    private PathText() {}

    /**
     * Replaces {@code root} where it stands as a whole path or the start of one: {@code /a/app/x} and {@code "/a/app"}
     * match, {@code /a/app2} and {@code /x/a/app} do not. Both separators match (tools write {@code C:/x} on Windows
     * too), and case does not matter on Windows.
     */
    public static String replaceRoot(String text, Path root, String replacement) {
        if (text == null || root == null) return text;
        String r = root.toString();
        if (r.isEmpty()) return text;
        Set<String> forms = new LinkedHashSet<>();
        forms.add(r);
        forms.add(r.replace('\\', '/'));
        forms.add(r.replace('/', '\\'));
        String out = text;
        for (String form : forms) out = replace(out, form, replacement);
        return out;
    }

    private static String replace(String text, String form, String replacement) {
        StringBuilder sb = null;
        int last = 0;
        int i = 0;
        while (i <= text.length() - form.length()) {
            if (text.regionMatches(WINDOWS, i, form, 0, form.length())
                    && (i == 0 || !partOfPath(text.charAt(i - 1)))
                    && (i + form.length() == text.length() || ends(form, text.charAt(i + form.length())))
                    && !leaves(text, i + form.length())) {
                if (sb == null) sb = new StringBuilder(text.length());
                sb.append(text, last, i).append(replacement);
                i += form.length();
                last = i;
            } else {
                i++;
            }
        }
        if (sb == null) return text;
        return sb.append(text, last, text.length()).toString();
    }

    /** {@code <root>/..}: the path leaves the root, it must stay as it is (two copies' parents differ). */
    private static boolean leaves(String text, int end) {
        if (end + 3 > text.length()) return false;
        char sep = text.charAt(end);
        if ((sep != '/' && sep != '\\') || !text.startsWith("..", end + 1)) return false;
        return end + 3 == text.length() || !(Character.isLetterOrDigit(text.charAt(end + 3)) || text.charAt(end + 3) == '.'
                || text.charAt(end + 3) == '_' || text.charAt(end + 3) == '-');
    }

    /** A character that continues a path before the root: the match would be the tail of another path. */
    private static boolean partOfPath(char c) {
        return Character.isLetterOrDigit(c) || c == '/' || c == '\\' || c == '.' || c == '_' || c == '-' || c == '~';
    }

    /** Whether the root ends before this character: a separator, a quote, a space, punctuation. */
    private static boolean ends(String form, char c) {
        if (c == '/' || c == '\\') return true;
        if (form.endsWith("/") || form.endsWith("\\")) return true; // a filesystem root: anything may follow
        return !(Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-' || c == '~');
    }
}
