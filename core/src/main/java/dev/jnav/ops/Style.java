package dev.jnav.ops;

/** How next-step hints are written: as MCP tool calls or as CLI commands. */
public enum Style {
    MCP, CLI;

    public String lookup(String q) {
        return this == MCP ? "java_lookup(\"" + q + "\")" : "jnav lookup \"" + q + "\"";
    }

    public String source(String name, int from, int to) {
        return this == MCP
                ? "java_source(\"" + name + "\", from_line=" + from + ", to_line=" + to + ")"
                : "jnav source \"" + name + "\" " + from + " " + to;
    }

    /** A file of one jar: the same path may be in several. */
    public String source(String path, int from, int to, String artifact) {
        return this == MCP
                ? "java_source(\"" + path + "\", from_line=" + from + ", to_line=" + to + ", artifact=\"" + artifact + "\")"
                : source(path, from, to) + " --artifact \"" + artifact + "\"";
    }

    /** Files of the jars whose name contains {@code artifact}. */
    public String source(String path, String artifact) {
        return this == MCP ? "java_source(\"" + path + "\", artifact=\"" + artifact + "\")" : source(path) + " --artifact \"" + artifact + "\"";
    }

    /** A search in a whole class. */
    public String search(String name, String find) {
        String text = find.replace("\"", "\\\"");
        return this == MCP ? "java_source(\"" + name + "\", find=\"" + text + "\")" : "jnav source \"" + name + "\" --find \"" + text + "\"";
    }

    /** @param to       null: to the end
     *  @param artifact null for a class */
    public String search(String name, String find, int from, Integer to, String artifact) {
        if (this == MCP) {
            String call = search(name, find);
            return call.substring(0, call.length() - 1) + ", from_line=" + from + (to == null ? "" : ", to_line=" + to)
                    + (artifact == null ? "" : ", artifact=\"" + artifact + "\"") + ")";
        }
        return "jnav source \"" + name + "\" " + from + (to == null ? "" : " " + to) + " --find \"" + find.replace("\"", "\\\"") + "\""
                + (artifact == null ? "" : " --artifact \"" + artifact + "\"");
    }

    /** The parameter of a source call that searches. */
    public String find() {
        return this == MCP ? "find=\"<text>\"" : "--find \"<text>\"";
    }

    public String source(String name) {
        return this == MCP ? "java_source(\"" + name + "\")" : "jnav source \"" + name + "\"";
    }

    /** The option of a lookup that shows private members too. */
    public String allMembers() {
        return this == MCP ? "all_members=true" : "--all";
    }
}
