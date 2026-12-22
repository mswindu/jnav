package dev.jnav.ops;

import java.nio.file.Path;

/** How next-step hints are written: as MCP tool calls or as CLI commands. */
public final class Style {
    public static final Style MCP = new Style(true, null);
    public static final Style CLI = new Style(false, null);

    private final boolean mcp;
    /** Named in every hint, null: in none. */
    private final String projectDir;

    private Style(boolean mcp, String projectDir) {
        this.mcp = mcp;
        this.projectDir = projectDir;
    }

    /**
     * With this directory in the hints. For a call that named a module: a next call without it would be about the whole project,
     * and might continue in another version of the same file.
     */
    public Style in(Path dir) {
        return new Style(mcp, dir.toString().replace('\\', '/'));
    }

    public String lookup(String q) {
        return mcp ? tool("java_lookup(\"" + q + "\"") : command("lookup \"" + q + "\"");
    }

    public String source(String name) {
        return mcp ? tool("java_source(\"" + name + "\"") : command("source \"" + name + "\"");
    }

    public String source(String name, int from, int to) {
        return mcp ? tool("java_source(\"" + name + "\", from_line=" + from + ", to_line=" + to)
                : command("source \"" + name + "\" " + from + " " + to);
    }

    /** A file of one jar: the same path may be in several. */
    public String source(String path, int from, int to, String artifact) {
        return mcp ? tool("java_source(\"" + path + "\", from_line=" + from + ", to_line=" + to + ", artifact=\"" + artifact + "\"")
                : command("source \"" + path + "\" " + from + " " + to + " --artifact \"" + artifact + "\"");
    }

    /** Files of the jars whose name contains {@code artifact}. */
    public String source(String path, String artifact) {
        return mcp ? tool("java_source(\"" + path + "\", artifact=\"" + artifact + "\"")
                : command("source \"" + path + "\" --artifact \"" + artifact + "\"");
    }

    /** A search in a whole class. */
    public String search(String name, String find) {
        String text = find.replace("\"", "\\\"");
        return mcp ? tool("java_source(\"" + name + "\", find=\"" + text + "\"") : command("source \"" + name + "\" --find \"" + text + "\"");
    }

    /** @param to       null: to the end
     *  @param artifact null for a class */
    public String search(String name, String find, int from, Integer to, String artifact) {
        String text = find.replace("\"", "\\\"");
        if (mcp) {
            return tool("java_source(\"" + name + "\", find=\"" + text + "\", from_line=" + from + (to == null ? "" : ", to_line=" + to)
                    + (artifact == null ? "" : ", artifact=\"" + artifact + "\""));
        }
        return command("source \"" + name + "\" " + from + (to == null ? "" : " " + to) + " --find \"" + text + "\""
                + (artifact == null ? "" : " --artifact \"" + artifact + "\""));
    }

    private String tool(String call) {
        return call + (projectDir == null ? "" : ", project_dir=\"" + projectDir + "\"") + ")";
    }

    private String command(String command) {
        return "jnav " + command + (projectDir == null ? "" : " --project \"" + projectDir + "\"");
    }

    /** The parameter of a source call that searches. */
    public String find() {
        return mcp ? "find=\"<text>\"" : "--find \"<text>\"";
    }

    /** The option of a lookup that shows private members too. */
    public String allMembers() {
        return mcp ? "all_members=true" : "--all";
    }
}
