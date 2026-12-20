package dev.jnav.ops;

import dev.jnav.util.Text;

import java.util.ArrayList;
import java.util.List;

/**
 * Forgiving parse of a lookup query. Accepts {@code Foo}, {@code a.b.Foo}, {@code Foo.Bar},
 * {@code Foo.bar}, {@code Foo#bar}, {@code Foo::bar}, {@code Foo.bar(String, int)}, {@code new Foo(..)},
 * generics and parameter names. Returns interpretations in the order they should be tried.
 *
 * @param member null for a class query; {@code <init>} for constructors. {@code init} and {@code constructor} stay as they
 *               are: they mean constructors only if the class has no method with that name
 * @param params null when parameters were not given
 */
public record Query(String classPart, String member, List<String> params) {

    public static List<Query> interpretations(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = stripWrapping(s);
        boolean ctor = false;
        if (s.startsWith("new ")) {
            ctor = true;
            s = s.substring(4).trim();
        }
        s = s.replaceFirst("^(class|interface|enum|record|@interface)\\s+", "");
        s = s.replace("::", "#").replace(".<init>", "#new").replace("#<init>", "#new");

        List<String> params = null;
        int p = s.indexOf('(');
        if (p >= 0) {
            int e = s.lastIndexOf(')');
            String inside = e > p ? s.substring(p + 1, e) : s.substring(p + 1);
            params = new ArrayList<>();
            for (String part : Text.splitTopLevel(Text.stripGenerics(inside), ',')) {
                String t = normalizeParam(part);
                if (!t.isEmpty()) params.add(t);
            }
            s = s.substring(0, p).trim();
        }
        s = Text.stripGenerics(s).replace('/', '.').replaceAll("\\s+", "");
        s = withoutLastDots(s);
        // "Foo.class", and file names as jnav prints them: "org/x/Foo.java" (already with dots here)
        if (s.endsWith(".class")) s = s.substring(0, s.length() - 6);
        else if (s.endsWith(".java")) s = s.substring(0, s.length() - 5);
        s = withoutLastDots(s);

        List<Query> out = new ArrayList<>();
        if (s.isEmpty()) return out;
        if (ctor) {
            out.add(new Query(s, "<init>", params));
            return out;
        }
        int hash = s.indexOf('#');
        if (hash >= 0) {
            out.add(new Query(s.substring(0, hash), memberName(s.substring(hash + 1)), params));
            return out;
        }
        if (params == null) out.add(new Query(s, null, null));
        int dot = s.lastIndexOf('.');
        // "Foo(String)", "org.x.Foo(String)", "Outer.Foo(String)": a constructor, if there is such a class; else a method
        if (params != null && (dot <= 0 || Character.isUpperCase(s.charAt(dot + 1)))) out.add(new Query(s, "<init>", params));
        if (dot > 0) out.add(new Query(s.substring(0, dot), memberName(s.substring(dot + 1)), params));
        return out;
    }

    private static String withoutLastDots(String s) {
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    static String stripWrapping(String s) {
        while (s.length() >= 2) {
            char a = s.charAt(0);
            char b = s.charAt(s.length() - 1);
            if ((a == '"' && b == '"') || (a == '\'' && b == '\'') || (a == '`' && b == '`')) s = s.substring(1, s.length() - 1).trim();
            else break;
        }
        return s;
    }

    private static String memberName(String m) {
        return switch (m) {
            case "new", "<init>" -> "<init>";
            default -> m;
        };
    }

    /** {@code final @NotNull java.util.List<String> items} becomes {@code List}; varargs become {@code []}. */
    static String normalizeParam(String part) {
        String t = Text.stripAnnotations(part).replaceAll("\\bfinal\\s+", "").trim();
        if (t.isEmpty()) return "";
        boolean varargs = t.contains("...");
        t = t.replace("...", " ").trim();
        String[] tokens = t.split("\\s+");
        String type = tokens[0];
        int dims = 0;
        while (type.endsWith("[]")) {
            dims++;
            type = type.substring(0, type.length() - 2);
        }
        // "String []args" and "String args[]"
        for (int i = 1; i < tokens.length; i++) dims += (tokens[i].length() - tokens[i].replace("[]", "").length()) / 2;
        if (varargs) dims++;
        return Text.lastSegment(type) + "[]".repeat(dims);
    }
}
