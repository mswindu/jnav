package dev.jnav.util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.UnaryOperator;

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

    /**
     * Whether {@code path} is {@link #isForeign} or a link inside {@code project} takes it to another computer. Links outside
     * the project are the user's own. Only links are read, the other computer is not contacted.
     */
    public static boolean leadsAway(Path path, Path project) {
        if (!Dirs.isWindows()) return false;
        Path p = path.toAbsolutePath().normalize();
        Path root = project.toAbsolutePath().normalize();
        if (isForeign(p, root)) return true;
        if (!p.startsWith(root)) return false;
        try {
            // the project is in use already, wherever it is
            Path real = root.toRealPath();
            return leadsAway(real.resolve(root.relativize(p)), real, NetworkPaths::linkTarget);
        } catch (IOException | UncheckedIOException | InvalidPathException e) {
            return true; // unknown where it leads
        }
    }

    /** {@code linkTarget}: where a link points, null for anything else. */
    static boolean leadsAway(Path path, Path project, UnaryOperator<Path> linkTarget) {
        Path p = path;
        for (int links = 0; links < MAX_LINKS; links++) {
            if (isForeign(p, project)) return true;
            Path next = firstLinkFollowed(p, linkTarget);
            if (next == null) return false;
            p = next;
        }
        return true; // a circle
    }

    /** The path with its first link replaced by the target, or null if there is no link in it. */
    private static Path firstLinkFollowed(Path path, UnaryOperator<Path> linkTarget) {
        Path at = path.getRoot();
        for (int i = 0; i < path.getNameCount(); i++) {
            at = at.resolve(path.getName(i));
            Path target = linkTarget.apply(at);
            if (target == null) continue;
            Path followed = at.resolveSibling(target);
            if (i + 1 < path.getNameCount()) followed = followed.resolve(path.subpath(i + 1, path.getNameCount()));
            return followed.normalize();
        }
        return null;
    }

    private static Path linkTarget(Path p) {
        try {
            return Files.isSymbolicLink(p) ? Files.readSymbolicLink(p) : null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A link to a path on another computer, also through other links. */
    public static boolean isForeignLink(Path p) {
        return Dirs.isWindows() && Files.isSymbolicLink(p) && leadsAway(p, p.toAbsolutePath().getParent());
    }

    /** {@link Files#isRegularFile}, but false for a link that leads to another computer. */
    public static boolean isFile(Path p) {
        return !isForeignLink(p) && Files.isRegularFile(p);
    }

    /** {@link Files#isDirectory}, but false for a link that leads to another computer. */
    public static boolean isDirectory(Path p) {
        return !isForeignLink(p) && Files.isDirectory(p);
    }
}
