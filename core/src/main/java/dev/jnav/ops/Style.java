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

    public String source(String name) {
        return this == MCP ? "java_source(\"" + name + "\")" : "jnav source \"" + name + "\"";
    }
}
