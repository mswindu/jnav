package dev.jnav.ops;

import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.source.MemberExtractor;
import dev.jnav.source.SourceProvider;
import dev.jnav.source.SourceText;
import dev.jnav.util.Text;
import dev.jnav.workspace.Workspace;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** {@code java_source}: a line range of a dependency class, or resource files from dependency jars. */
public final class SourceOp {
    private static final int DEFAULT_LINES = 300;
    private static final int MAX_LINES = 400;
    private static final int MAX_RESOURCE_CHARS = 8_000;
    private static final Set<String> RESOURCE_EXT = Set.of(
            "xml", "properties", "json", "imports", "factories", "yml", "yaml", "txt", "sql", "mf", "conf",
            "xsd", "dtd", "handlers", "schemas", "list", "html", "md", "toml", "provider", "processor");

    private SourceOp() {}

    public static String run(ClassIndex ix, Workspace ws, String name, Integer from, Integer to, String artifact, Style st) {
        String note = ws.incompleteNote();
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return "Empty name. Examples: " + st.source("org.springframework.web.client.RestClient")
                + ", " + st.source("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        if (isResource(n)) return Lookup.cap(Lookup.withNote(resource(ix, n, from, to, artifact), note));
        // file names as jnav prints them: org/x/Foo.java
        n = n.replaceFirst("\\.(java|class)$", "");

        Resolver rs = new Resolver(ix, ws.javaReleases());
        List<String> classes = rs.findClasses(n, false);
        // libraries and packages before names in another case, as in Lookup.run
        if (classes.isEmpty() && !n.contains(".") && !LibraryOutline.isCoordinates(n)) classes = rs.findClasses(n);
        if (classes.isEmpty()) {
            String library = LibraryOutline.run(ix, n, note, st);
            if (library != null) return Lookup.cap(Lookup.withNote(library, note));
            classes = rs.findClasses(n);
        }
        if (classes.isEmpty()) {
            String redirect = Lookup.projectRedirect(ws, Query.interpretations(n));
            if (redirect != null) return redirect;
            return Lookup.withNote(Lookup.notFound(rs, n, Query.interpretations(n), note), note);
        }
        if (classes.size() > 1) return Lookup.withNote(Lookup.classList(rs, n, classes, st), note);
        ClassRef ref = rs.ref(classes.get(0));
        SourceProvider.Found found = SourceProvider.find(ref);
        SourceText stx = found.text();
        if (stx == null) {
            String structure = st.lookup(ref.javaName());
            String answer = switch (found.status()) {
                case DECOMPILING -> "No sources jar for " + ref.javaName() + " (" + rs.where(ref) + "); its code is being "
                        + "decompiled right now (large classes take up to a minute). Repeat this same call in a minute. "
                        + "The structure is available now: " + structure;
                case BUSY -> "No sources jar for " + ref.javaName() + " (" + rs.where(ref) + "); the decompiler is busy with "
                        + "other classes right now. Repeat this same call in a minute. The structure is available now: " + structure;
                default -> "No source for " + ref.javaName() + " (" + rs.where(ref)
                        + "): no sources jar and decompilation failed. The structure is available: " + structure;
            };
            return Lookup.withNote(answer, note);
        }
        String[] lines = stx.lines();
        int total = lines.length;
        int a;
        int b;
        if (from == null && to == null && ref.binaryName().contains("$")) {
            MemberExtractor.Range r = MemberExtractor.typeRange(stx.cu(), ref.nestedPath());
            a = r != null ? r.startLine() : 1;
            b = r != null ? r.endLine() : DEFAULT_LINES;
        } else {
            a = from == null ? 1 : from;
            b = to == null ? a + DEFAULT_LINES - 1 : to;
        }
        a = Math.max(1, Math.min(a, total));
        b = Math.max(a, Math.min(b, total));
        if (b - a + 1 > MAX_LINES) b = a + MAX_LINES - 1;

        String file = ref.topLevelBinary();
        StringBuilder sb = new StringBuilder();
        sb.append(stx.path).append(" — ").append(stx.originLabel()).append(", from ").append(rs.where(ref)).append('\n');
        sb.append("Lines ").append(a).append('-').append(b).append(" of ").append(total).append(":\n");
        sb.append(Text.numbered(lines, a, b));
        if (b < total) sb.append("More: ").append(st.source(file, b + 1, Math.min(total, b + DEFAULT_LINES))).append('\n');
        return Lookup.cap(Lookup.withNote(sb.toString(), note));
    }

    static boolean isResource(String n) {
        if (n.contains("*") || n.startsWith("META-INF")) return true;
        String last = n.substring(n.lastIndexOf('/') + 1);
        int dot = last.lastIndexOf('.');
        if (dot < 0) return false;
        String ext = last.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (ext.equals("class") || ext.equals("java")) return false;
        return n.contains("/") || RESOURCE_EXT.contains(ext);
    }

    static Pattern glob(String g) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < g.length(); i++) {
            char c = g.charAt(i);
            if (c == '*') {
                if (i + 1 < g.length() && g.charAt(i + 1) == '*') {
                    re.append(".*");
                    i++;
                } else {
                    re.append("[^/]*");
                }
            } else if (c == '?') {
                re.append("[^/]");
            } else {
                re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(re.toString());
    }

    private record Hit(Container c, String path) {}

    static String resource(ClassIndex ix, String name, Integer from, Integer to, String artifact) {
        String n = name.startsWith("/") ? name.substring(1) : name;
        Pattern p = n.contains("*") || n.contains("?") ? glob(n) : null;
        List<Hit> hits = new ArrayList<>();
        for (Container c : ix.containers()) {
            if (c.isJdk()) continue;
            if (artifact != null && !artifact.isBlank() && !c.label().contains(artifact.trim())) continue;
            for (String r : c.resourceNames()) {
                boolean match = p != null ? p.matcher(r).matches() : (r.equals(n) || r.endsWith("/" + n));
                if (match) hits.add(new Hit(c, r));
                if (hits.size() >= 200) break;
            }
        }
        if (hits.isEmpty()) {
            return "No resource matching '" + name + "' in the dependency jars"
                    + (artifact == null || artifact.isBlank() ? "" : " of artifacts containing '" + artifact + "'") + ".\n";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(hits.size()).append(hits.size() == 1 ? " file matches" : " files match").append(" '").append(name).append("'.\n");
        int shown = 0;
        for (Hit h : hits) {
            if (shown >= 3 || sb.length() > 16_000) break;
            shown++;
            sb.append("\n== ").append(h.path()).append("  (").append(ix.where(h.c())).append(")\n");
            try {
                byte[] b = h.c().readResource(h.path());
                String text = b == null ? null : decodeText(b);
                if (text == null) {
                    sb.append("(binary file, ").append(b == null ? 0 : b.length).append(" bytes)\n");
                    continue;
                }
                String[] lines = Text.lines(text);
                int a = from == null ? 1 : Math.max(1, from);
                int e = to == null ? lines.length : Math.min(lines.length, to);
                String body = Text.numbered(lines, a, e);
                if (body.length() > MAX_RESOURCE_CHARS) {
                    body = body.substring(0, MAX_RESOURCE_CHARS) + "\n... truncated; pass from_line/to_line to read further\n";
                }
                sb.append(body);
            } catch (IOException ex) {
                sb.append("(cannot read: ").append(ex.getMessage()).append(")\n");
            }
        }
        if (hits.size() > shown) {
            sb.append("\nOther matches (narrow with the artifact parameter):\n");
            for (Hit h : hits.subList(shown, Math.min(hits.size(), shown + 30))) {
                sb.append("- ").append(h.path()).append("  (").append(h.c().label()).append(")\n");
            }
            if (hits.size() > shown + 30) sb.append("... and ").append(hits.size() - shown - 30).append(" more\n");
        }
        return sb.toString();
    }

    private static String decodeText(byte[] b) {
        for (byte x : b) if (x == 0) return null;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return new String(b, StandardCharsets.ISO_8859_1);
        }
    }
}
