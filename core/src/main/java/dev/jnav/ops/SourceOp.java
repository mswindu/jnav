package dev.jnav.ops;

import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.source.Members;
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
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** {@code java_source}: a line range of a dependency class, or resource files from dependency jars; or a text in them. */
public final class SourceOp {
    private static final int DEFAULT_LINES = 300;
    private static final int MAX_LINES = 400;
    /** A shorter comment at the start of a file is shown: to say that it is there costs as much. */
    private static final int MIN_SKIPPED_LINES = 4;
    private static final int MAX_RESOURCE_CHARS = 8_000;
    /** Files listed after the ones whose content is shown. */
    private static final int MAX_LISTED_FILES = 30;
    /** All that a search shows. */
    private static final int MAX_FOUND_CHARS = 8_000;
    private static final int MAX_SEARCHED_FILES = 1_000;
    private static final Set<String> RESOURCE_EXT = Set.of(
            "xml", "properties", "json", "imports", "factories", "yml", "yaml", "txt", "sql", "mf", "conf",
            "xsd", "dtd", "handlers", "schemas", "list", "html", "md", "toml", "provider", "processor");

    private SourceOp() {}

    /** @param find show only the lines with this text, see {@link TextSearch}; null: show the lines from..to */
    public static String run(ClassIndex ix, Workspace ws, String name, Integer from, Integer to, String find, String artifact, Style st) {
        TextSearch search = TextSearch.of(find);
        Resolver rs = new Resolver(ix, ws.modules()); // before the note, which tells if the index was replaced meanwhile
        String note = ws.incompleteNote(ix);
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return "Empty name. Examples: " + st.source("org.springframework.web.client.RestClient")
                + ", " + st.source("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        // files are chosen by artifact, classes are not: LICENSE of a jar is not a class named License
        List<Hit> files = isResource(n) || artifact != null && !artifact.isBlank() ? files(ix, n, artifact) : List.of();
        if (search != null && !files.isEmpty()) return Lookup.answer(searchFiles(ix, n, files, from, to, search, st), note);
        if (isResource(n) || !files.isEmpty()) return Lookup.answer(resource(ix, n, files, from, to, artifact, st), note);
        // file names as jnav prints them: org/x/Foo.java
        n = n.replaceFirst("\\.(java|class)$", "");

        List<String> classes = rs.findClasses(n, false);
        // libraries and packages before names in another case, as in Lookup.run
        if (classes.isEmpty() && !n.contains(".") && !LibraryOutline.isCoordinates(n)) classes = rs.findClasses(n);
        if (classes.isEmpty()) {
            String library = LibraryOutline.run(rs, ws, n, note, st);
            if (library != null) return Lookup.answer(library, note);
            classes = rs.findClasses(n);
        }
        if (classes.isEmpty()) {
            String redirect = Lookup.projectRedirect(ws, Query.interpretations(n), note);
            if (redirect != null) return redirect;
            return Lookup.answer(Lookup.notFound(rs, ws, n, Query.interpretations(n), note), note);
        }
        if (classes.size() > 1) return Lookup.answer(Lookup.classList(rs, n, classes, st), note);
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
            return Lookup.answer(answer, note);
        }
        String[] lines = withoutLastLineBreak(stx.lines());
        int total = lines.length;
        String notes = Lookup.ownClassNote(rs, ws, ref);
        // not again for each part of a long file
        if (search != null || from == null) notes += LibraryVersions.note(rs, ref);
        if (search != null) {
            String title = notes + stx.path + " — " + stx.originLabel() + ", from " + rs.where(ref) + "\n";
            String matches = searched(lines, from, to, search, MAX_FOUND_CHARS, ref.topLevelBinary(), null, st);
            return Lookup.answer(title + matches + (isNone(matches) ? superclass(rs, ref, search, st) : ""), note);
        }
        int a;
        int b;
        boolean nested = false;
        if (from == null && to == null && ref.binaryName().contains("$")) {
            Members.Range r = stx.members().type(ref.nestedPath());
            a = r != null ? r.startLine() : 1;
            b = r != null ? r.endLine() : DEFAULT_LINES;
            nested = r != null;
        } else {
            a = from == null ? 1 : from;
            b = to == null ? a + DEFAULT_LINES - 1 : to;
        }
        int comment = from == null && !nested ? commentBeforePackage(lines) : 0;
        if (comment >= MIN_SKIPPED_LINES && (to == null || to > comment)) {
            a = comment + 1;
            if (to == null) b = a + DEFAULT_LINES - 1;
        } else {
            comment = 0;
        }
        a = Math.max(1, Math.min(a, total));
        b = Math.max(a, Math.min(b, total));
        Shown shown = show(lines, a, Math.min(b, a + MAX_LINES - 1), Lookup.MAX_CHARS);

        String file = ref.topLevelBinary();
        StringBuilder sb = new StringBuilder(notes);
        sb.append(stx.path).append(" — ").append(stx.originLabel()).append(", from ").append(rs.where(ref)).append('\n');
        sb.append("Lines ").append(a).append('-').append(shown.last()).append(" of ").append(total)
                .append(comment > 0 ? " (1-" + comment + ": a comment, not shown)" : "").append(":\n");
        sb.append(shown.text());
        if (nested && shown.last() == b) sb.append(ref.simpleName()).append(" ends here. The rest of the file: ").append(st.source(file)).append('\n');
        else if (shown.last() < total) sb.append("More: ").append(st.source(file, shown.last() + 1, Math.min(total, shown.last() + DEFAULT_LINES)))
                .append(". To search in the file: ").append(st.find()).append('\n');
        return Lookup.answer(sb.toString(), note);
    }

    /** The lines with the text, or that there are none. @param artifact the jar of a file, null for a class */
    private static String searched(String[] lines, Integer from, Integer to, TextSearch search, int maxChars, String name, String artifact,
                                   Style st) {
        int total = lines.length;
        int a = from == null ? 1 : Math.max(1, Math.min(from, total));
        int b = to == null ? total : Math.max(a, Math.min(to, total));
        boolean all = a == 1 && b == total;
        TextSearch.Found found = search.in(lines, a, b, maxChars);
        String where = all ? total + " lines" : "the lines " + a + "-" + b;
        if (found.count() == 0) {
            return "None of " + (all ? "the " : "") + where + " contains " + search.quoted() + " (searched as plain text in any case; a|b finds either).\n";
        }
        String more = found.more() == 0 ? "" : "... " + found.more() + " more: " + st.search(name, search.text(), found.next(), to, artifact) + "\n";
        return found.count() + " of " + where + (found.count() == 1 ? " contains " : " contain ") + search.quoted() + ":\n" + found.text() + more;
    }

    private static boolean isNone(String searched) {
        return searched.startsWith("None ");
    }

    /** Where to search on: the inherited code is in another file. Empty if there is none. */
    private static String superclass(Resolver rs, ClassRef ref, TextSearch search, Style st) {
        String name;
        try {
            name = ClassModel.readLight(ref).node.superName;
        } catch (IOException e) {
            return ""; // only a hint
        }
        if (name == null || Set.of("java/lang/Object", "java/lang/Enum", "java/lang/Record").contains(name)) return "";
        String superclass = name.replace('/', '.');
        if (rs.index().refs(superclass).isEmpty() || rs.ref(superclass).topLevelBinary().equals(ref.topLevelBinary())) return "";
        String shown = superclass.replace('$', '.');
        return ref.simpleName() + " extends " + shown + ", whose code is in another file: " + st.search(shown, search.text()) + "\n";
    }

    /** Of one file what is found in it, of several only those with the text. */
    private static String searchFiles(ClassIndex ix, String name, List<Hit> hits, Integer from, Integer to, TextSearch search, Style st) {
        StringBuilder found = new StringBuilder();
        List<Hit> notShown = new ArrayList<>();
        int withText = 0;
        int binary = 0;
        List<String> unreadable = new ArrayList<>();
        for (Hit h : hits.subList(0, Math.min(MAX_SEARCHED_FILES, hits.size()))) {
            String title = "\n== " + h.path() + "  (" + ix.where(h.c()) + ")\n";
            byte[] b;
            try {
                b = h.c().readResource(h.path());
            } catch (IOException ex) {
                unreadable.add(h.path() + " (" + ex.getMessage() + ")");
                continue;
            }
            String text = b == null ? null : decodeText(b);
            if (text == null) {
                binary++;
                if (hits.size() == 1) found.append(title).append("(binary file, ").append(b == null ? 0 : b.length).append(" bytes, not searched)\n");
                continue;
            }
            int room = MAX_FOUND_CHARS - found.length() - title.length();
            String[] lines = withoutLastLineBreak(Text.lines(text));
            String part = searched(lines, from, to, search, Math.max(room, 0), h.path(), h.c().label(), st);
            boolean none = isNone(part);
            if (none && hits.size() > 1) continue;
            if (!none) withText++;
            if (withText > 1 && part.length() > room) notShown.add(h);
            else found.append(title).append(part);
        }

        StringBuilder sb = new StringBuilder();
        sb.append(hits.size()).append(hits.size() == 1 ? " file matches '" : " files match '").append(name).append('\'');
        if (hits.size() > 1) {
            sb.append(", ").append(withText == 0 ? "none" : withText).append(" of them ").append(withText > 1 ? "contain " : "contains ").append(search.quoted());
            if (withText == 0) sb.append(" (searched as plain text in any case; a|b finds either)");
        }
        sb.append(".\n");
        if (hits.size() > MAX_SEARCHED_FILES) {
            sb.append("Only the first ").append(MAX_SEARCHED_FILES).append(" files were searched: name a directory or, with artifact, a jar.\n");
        }
        if (binary > 0 && hits.size() > 1) sb.append(binary).append(binary == 1 ? " binary file was" : " binary files were").append(" not searched.\n");
        if (!unreadable.isEmpty()) sb.append("Cannot be read: ").append(Lookup.firstOf(unreadable, 5)).append('\n');
        sb.append(found);
        if (!notShown.isEmpty()) {
            sb.append("\nAlso in ").append(notShown.size()).append(notShown.size() == 1 ? " other file:\n" : " other files:\n");
            for (Hit h : notShown.subList(0, Math.min(MAX_LISTED_FILES, notShown.size()))) {
                sb.append("- ").append(h.path()).append("  (").append(h.c().label()).append(")\n");
            }
            if (notShown.size() > MAX_LISTED_FILES) sb.append("... and ").append(notShown.size() - MAX_LISTED_FILES).append(" more\n");
        }
        return sb.toString();
    }

    /** Number of lines before the declaration of the package if they hold only comments, such as a license; else 0. */
    private static int commentBeforePackage(String[] lines) {
        boolean inComment = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (!inComment && line.startsWith("package ")) return i;
            if (!inComment && line.startsWith("/*")) {
                inComment = true;
                line = line.substring(2);
            }
            if (inComment) {
                int end = line.indexOf("*/");
                if (end < 0) continue;
                inComment = false;
                line = line.substring(end + 2).strip();
            }
            if (!line.isEmpty() && !line.startsWith("//")) return 0;
        }
        return 0;
    }

    /** @param last number of the last line in the text */
    private record Shown(String text, int last) {}

    /** Lines {@code from..to}, as many as fit: at least one, if need be in part, so that the next call gets further. */
    private static Shown show(String[] lines, int from, int to, int maxChars) {
        int numberWidth = String.valueOf(to).length() + 3; // "12| " and the line break
        int last = from - 1;
        int chars = 0;
        while (last < to && chars + lines[last].length() + numberWidth <= maxChars) chars += lines[last++].length() + numberWidth;
        if (last >= from) return new Shown(Text.numbered(lines, from, last), last);
        String line = lines[from - 1];
        return new Shown(from + "| " + line.substring(0, maxChars) + "\n(line " + from + " has " + line.length() + " characters, only the first "
                + maxChars + " can be shown)\n", from);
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

    /** The line break at the end of a file does not start another line. */
    private static String[] withoutLastLineBreak(String[] lines) {
        int last = lines.length - 1;
        return last > 0 && lines[last].isEmpty() ? Arrays.copyOf(lines, last) : lines;
    }

    private static List<Hit> files(ClassIndex ix, String name, String artifact) {
        String n = name.startsWith("/") ? name.substring(1) : name;
        Pattern p = n.contains("*") || n.contains("?") ? glob(n) : null;
        List<Hit> hits = new ArrayList<>();
        for (Container c : ix.containers()) {
            if (c.isJdk()) continue;
            if (artifact != null && !artifact.isBlank() && !c.label().contains(artifact.trim())) continue;
            for (String r : c.resourceNames()) {
                boolean match = p != null ? p.matcher(r).matches() : (r.equals(n) || r.endsWith("/" + n));
                if (match) hits.add(new Hit(c, r));
            }
        }
        return hits;
    }

    private static String resource(ClassIndex ix, String name, List<Hit> hits, Integer from, Integer to, String artifact, Style st) {
        if (hits.isEmpty()) {
            return "No resource matching '" + name + "' in the dependency jars"
                    + (artifact == null || artifact.isBlank() ? "" : " of artifacts containing '" + artifact + "'") + ".\n";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(hits.size()).append(hits.size() == 1 ? " file matches" : " files match").append(" '").append(name).append("'.\n");
        int shown = 0;
        for (Hit h : hits) {
            // what is left for this file; the list of the other matches needs room too
            int room = Math.min(MAX_RESOURCE_CHARS, Lookup.MAX_CHARS - 4_000 - sb.length());
            if (shown >= 3) break;
            String title = "\n== " + h.path() + "  (" + ix.where(h.c()) + ")\n";
            try {
                byte[] b = h.c().readResource(h.path());
                String text = b == null ? null : decodeText(b);
                String[] lines = text == null ? new String[0] : withoutLastLineBreak(Text.lines(text));
                int first = from == null ? 1 : Math.max(1, Math.min(from, lines.length));
                // alone in an answer it would have more room
                if (shown > 0 && lines.length > 0 && lines[first - 1].length() + 20 > room) break;
                shown++;
                sb.append(title);
                if (text == null) {
                    sb.append("(binary file, ").append(b == null ? 0 : b.length).append(" bytes)\n");
                    continue;
                }
                int total = lines.length;
                int end = to == null ? total : Math.max(first, Math.min(to, total));
                Shown part = show(lines, first, end, room);
                if (first > 1 || part.last() < total) sb.append("Lines ").append(first).append('-').append(part.last()).append(" of ").append(total).append(":\n");
                sb.append(part.text());
                if (part.last() < total) {
                    sb.append("More: ").append(st.source(h.path(), part.last() + 1, Math.min(total, part.last() + DEFAULT_LINES), h.c().label())).append('\n');
                }
            } catch (IOException ex) {
                shown++;
                sb.append(title).append("(cannot read: ").append(ex.getMessage()).append(")\n");
            }
        }
        if (hits.size() > shown) {
            Hit next = hits.get(shown);
            int listed = Math.min(hits.size(), shown + MAX_LISTED_FILES);
            sb.append('\n');
            if (listed < hits.size()) {
                sb.append(hits.size() - shown).append(" other matches, the first ").append(MAX_LISTED_FILES).append(" are listed.");
                String narrower = narrowerSearch(ix, name, hits, hits.get(listed), st);
                if (narrower != null) sb.append(" To see fewer, narrow the search, e.g. ").append(narrower);
                sb.append('\n');
            }
            sb.append("Other matches, each can be read with its jar, e.g. ")
                    .append(st.source(next.path(), 1, DEFAULT_LINES, next.c().label())).append(":\n");
            for (Hit h : hits.subList(shown, listed)) {
                sb.append("- ").append(h.path()).append("  (").append(h.c().label()).append(")\n");
            }
            if (listed < hits.size()) sb.append("... and ").append(hits.size() - listed).append(" more\n");
        }
        return sb.toString();
    }

    /**
     * A call that finds {@code notListed} among fewer files: the same search in its jar or, if that is no narrower, the files
     * next to it whose names start alike. Null if neither helps: many jars with the same label have the same file.
     */
    private static String narrowerSearch(ClassIndex ix, String name, List<Hit> hits, Hit notListed, Style st) {
        String jar = notListed.c().label();
        // labels are not unique and one may contain another (1.0 and 1.0.1), so every search is tried before it is advised
        if (files(ix, name, jar).size() < hits.size()) return st.source(name, jar);
        String path = notListed.path();
        for (int end = path.lastIndexOf('/') + 1; end <= path.length(); end++) {
            String start = path.substring(0, end) + "*";
            if (files(ix, start, jar).size() <= MAX_LISTED_FILES) return st.source(start, jar);
        }
        return null;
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
