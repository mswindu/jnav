package dev.jnav.workspace;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One workspace per start directory within a process. */
public final class Workspaces {
    private final Map<Path, Workspace> map = new ConcurrentHashMap<>();
    private final boolean verbose;

    public Workspaces(boolean verbose) {
        this.verbose = verbose;
    }

    public Workspace get(Path dir) {
        return map.computeIfAbsent(dir.toAbsolutePath().normalize(), d -> new Workspace(d, verbose));
    }
}
