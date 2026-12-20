package dev.jnav.util;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Text {
    private static final Pattern QUALIFIED = Pattern.compile("[A-Za-z_][\\w$]*(?:\\.[A-Za-z_][\\w$]*)+");
    private static final Pattern ANNOTATION = Pattern.compile("@[\\w.]+(\\([^)]*\\))?\\s*");

    /** A drive letter follows: {@code file://C:\\dir} has no user. */
    private static final String NOT_A_DRIVE = "(?![A-Za-z]:[/\\\\])";
    /** {@code user:password@} of a URL, up to the last @ before the path (a password may hold an @ itself). */
    private static final Pattern USERINFO = Pattern.compile("(://)" + NOT_A_DRIVE + "[^/\\s\"<>]*@");
    /** A URL cut inside its password: nothing follows. {@code host:8080} and {@code [::1]:80} are not that. */
    private static final Pattern CUT_USERINFO = Pattern.compile(
            "(://)" + NOT_A_DRIVE + "[^/\\s@:'\"<>\\[]+:(?!\\d{1,5}(?!\\w))[^/\\s@'\"<>]++(?!/)");

    private Text() {}

    /**
     * Hides credentials in the URLs of a build tool's text (https://user:${env.TOKEN}@host/...): it goes to a model, the
     * cache and the log. Call it before the text is cut: a cut can take the @ that shows what is a password.
     */
    public static String withoutCredentials(String text) {
        if (text == null || !text.contains("://")) return text;
        return CUT_USERINFO.matcher(USERINFO.matcher(text).replaceAll("$1***@")).replaceAll("$1***");
    }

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

    /** Like {@link #levenshtein}, but two swapped letters are one mistake, as a typist makes it. */
    public static int typos(String a, String b) {
        a = a.toLowerCase(Locale.ROOT);
        b = b.toLowerCase(Locale.ROOT);
        int[][] d = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) d[i][0] = i;
        for (int j = 0; j <= b.length(); j++) d[0][j] = j;
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                d[i][j] = Math.min(Math.min(d[i][j - 1], d[i - 1][j]) + 1, d[i - 1][j - 1] + cost);
                boolean swapped = i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1);
                if (swapped) d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
            }
        }
        return d[a.length()][b.length()];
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

    /**
     * Text of compiler output as a shell saved or piped it: UTF-8 or UTF-16 (Windows PowerShell 5.1 writes UTF-16
     * with {@code >}), with or without a BOM, else the system encoding (a localized javac). Never fails.
     */
    public static String decode(byte[] b) {
        String nativeEncoding = System.getProperty("native.encoding");
        Charset system;
        try {
            system = nativeEncoding == null ? Charset.defaultCharset() : Charset.forName(nativeEncoding);
        } catch (IllegalArgumentException e) {
            system = Charset.defaultCharset();
        }
        return decode(b, system);
    }

    static String decode(byte[] b, Charset fallback) {
        int n = b.length;
        if (n >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) {
            return new String(b, 3, n - 3, StandardCharsets.UTF_8);
        }
        if (n >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE) return new String(b, 2, n - 2, StandardCharsets.UTF_16LE);
        if (n >= 2 && (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF) return new String(b, 2, n - 2, StandardCharsets.UTF_16BE);
        Charset utf16 = utf16WithoutBom(b);
        if (utf16 != null) return new String(b, utf16);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return new String(b, fallback); // replaces what it cannot read
        }
    }

    /** UTF-16 without a BOM: in mostly-ASCII text every other byte is NUL (that is valid UTF-8, so it needs a check). */
    private static Charset utf16WithoutBom(byte[] b) {
        int n = Math.min(b.length, 512) & ~1;
        if (n < 4) return null;
        int evenNul = 0;
        int oddNul = 0;
        for (int i = 0; i < n; i += 2) {
            if (b[i] == 0) evenNul++;
            if (b[i + 1] == 0) oddNul++;
        }
        int pairs = n / 2;
        // UTF-8 and single-byte text never contain NUL; a few on the other side are characters like U+0400
        if (oddNul >= pairs * 0.8 && evenNul <= pairs * 0.05) return StandardCharsets.UTF_16LE;
        if (evenNul >= pairs * 0.8 && oddNul <= pairs * 0.05) return StandardCharsets.UTF_16BE;
        return null;
    }

    public static String[] lines(String text) {
        return text.split("\r?\n", -1);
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
