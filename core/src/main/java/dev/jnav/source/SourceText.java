package dev.jnav.source;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import dev.jnav.util.Text;

/** Source text of a top-level class with its origin. */
public final class SourceText {
    public enum Origin { SOURCE, DECOMPILED }

    public final String text;
    public final Origin origin;
    /** Where the text came from: {@code sources.jar}, {@code src.zip}, {@code Vineflower}. */
    public final String detail;
    /** Path of the file inside the sources archive, e.g. {@code org/x/Foo.java}. */
    public final String path;
    private String[] lines;
    private CompilationUnit cu;
    private boolean parsed;

    public SourceText(String text, Origin origin, String detail, String path) {
        this.text = text;
        this.origin = origin;
        this.detail = detail;
        this.path = path;
    }

    public synchronized String[] lines() {
        if (lines == null) lines = Text.lines(text);
        return lines;
    }

    /** Parsed tree, or null if the text cannot be parsed. */
    public synchronized CompilationUnit cu() {
        if (!parsed) {
            parsed = true;
            try {
                ParserConfiguration cfg = new ParserConfiguration()
                        .setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE);
                ParseResult<CompilationUnit> r = new JavaParser(cfg).parse(text);
                cu = r.getResult().orElse(null);
            } catch (RuntimeException | StackOverflowError e) {
                cu = null;
            }
        }
        return cu;
    }

    public String originLabel() {
        return origin == Origin.SOURCE ? "source (" + detail + ")" : "decompiled (" + detail + ", no sources available)";
    }
}
