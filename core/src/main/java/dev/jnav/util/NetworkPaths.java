package dev.jnav.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Windows paths on other computers ({@code \\host\share\...}). Opening one, even to see whether it exists, makes Windows
 * connect to the host and offer it the user's login. So jnav does not follow such a path or a link to one that comes
 * from a project the user may not have trusted, or from an agent.
 */
public final class NetworkPaths {
    /** Links that lead to links: more than any real project has. */
    private static final int MAX_LINKS = 20;

    private NetworkPaths() {}

    /** On a share other than the one {@code known} is on. The shares of WSL are this computer. Looks at the text only. */
    public static boolean isForeign(Path p, Path known) {
        Path share = p.getRoot();
        if (!Dirs.isWindows() || share == null || !share.toString().startsWith("\\\\")) return false;
        String s = share.toString().toLowerCase(Locale.ROOT);
        if (s.startsWith("\\\\wsl$\\") || s.startsWith("\\\\wsl.localhost\\")) return false;
        return !share.equals(known.getRoot());
    }

    /** {@link Files#isRegularFile}, but false for a link that leads to another computer. */
    public static boolean isFile(Path p) {
        return !isForeignLink(p) && Files.isRegularFile(p);
    }

    /** {@link Files#isDirectory}, but false for a link that leads to another computer. */
    public static boolean isDirectory(Path p) {
        return !isForeignLink(p) && Files.isDirectory(p);
    }

    /** A link to a path on another computer, also through other links. The computer is not contacted. */
    public static boolean isForeignLink(Path p) {
        if (!Dirs.isWindows() || !Files.isSymbolicLink(p)) return false;
        try {
            // the directory is in use already, wherever it is; only what the link adds to it is in question
            Path dir = p.toAbsolutePath().getParent().toRealPath();
            return leadsAway(dir.resolve(Files.readSymbolicLink(p)).normalize(), dir, MAX_LINKS);
        } catch (IOException | InvalidPathException e) {
            return true; // unknown where it leads
        }
    }

    private static boolean leadsAway(Path path, Path known, int linksLeft) throws IOException {
        if (isForeign(path, known) || linksLeft == 0) return true;
        Path at = path.getRoot();
        for (int i = 0; i < path.getNameCount(); i++) {
            at = at.resolve(path.getName(i));
            if (!Files.isSymbolicLink(at)) continue;
            Path target = at.resolveSibling(Files.readSymbolicLink(at));
            if (i + 1 < path.getNameCount()) target = target.resolve(path.subpath(i + 1, path.getNameCount()));
            return leadsAway(target.normalize(), known, linksLeft - 1);
        }
        return false;
    }
}
