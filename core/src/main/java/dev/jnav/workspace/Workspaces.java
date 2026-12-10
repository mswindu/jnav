package dev.jnav.workspace;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One workspace per start directory within a process. */
public final class Workspaces {
    private final Map<Path, Workspace> map = new ConcurrentHashMap<>();
    private final boolean verbose;
    private final Workspace.ToolRunner tools;

    public Workspaces(boolean verbose) {
        this(verbose, Workspace.BUILD_TOOLS);
    }

    /** Tests: build tools replaced, none may run for real. */
    Workspaces(boolean verbose, Workspace.ToolRunner tools) {
        this.verbose = verbose;
        this.tools = tools;
    }

    public Workspace get(Path dir) {
        return map.computeIfAbsent(dir.toAbsolutePath().normalize(), d -> new Workspace(d, verbose, tools));
    }
}
