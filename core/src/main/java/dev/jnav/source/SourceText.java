package dev.jnav.source;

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
    private Members members;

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

    /** Where the types and members are in the text. */
    public synchronized Members members() {
        if (members == null) members = Members.parse(text);
        return members;
    }

    public String originLabel() {
        return origin == Origin.SOURCE ? "source (" + detail + ")" : "decompiled (" + detail + ", no sources available)";
    }
}
