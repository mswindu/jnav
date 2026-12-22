package dev.jnav.ops;

import dev.jnav.build.BuildDiscovery;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.MavenSetup;
import dev.jnav.config.Trust;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** {@code jnav trust} and {@code jnav untrust}. */
public final class TrustOp {
    /** What to trust: the builds found now, or the directory itself with every build that appears in it later. */
    public enum Scope { BUILDS, FOLDER }

    public record Answer(int exitCode, String text) {}

    private TrustOp() {}

    /**
     * Trusts the root of each build found for {@code dir}: trust is checked on the root, which lies above {@code dir}
     * when the user runs this in a module.
     */
    public static Answer trust(Path dir, Scope scope, boolean evenIfTooBroad) throws IOException {
        Path start = Trust.canonical(dir);
        // before the search for builds: in the home directory it would take minutes
        if (!evenIfTooBroad && Trust.tooBroad(start) != null) return refused(start);
        List<BuildRoot> builds = BuildDiscovery.discover(start);
        if (builds.isEmpty() && scope == Scope.BUILDS) {
            return new Answer(1, "No Gradle or Maven build found in " + start + ": nothing was trusted.\n"
                    + "To trust the directory for builds that appear in it later: jnav trust \"" + start + "\" --folder\n");
        }
        List<Path> roots = builds.stream().map(BuildRoot::dir).toList();
        List<Path> above = roots.stream().filter(r -> !r.startsWith(start)).toList();
        boolean inBuild = !above.isEmpty() && above.size() == roots.size();
        List<Path> targets = roots;
        if (scope == Scope.FOLDER && !inBuild) {
            targets = new ArrayList<>(List.of(start));
            // trusting the folder alone would not allow these: trust is checked on the root of the build above a module
            targets.addAll(above);
        }
        if (!evenIfTooBroad) {
            for (Path t : targets) {
                if (Trust.tooBroad(t) != null) return refused(t);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Path t : targets) {
            sb.append("Trusted: ").append(evenIfTooBroad ? Trust.addEvenIfTooBroad(t) : Trust.add(t)).append('\n');
        }
        sb.append("jnav may now run Gradle/Maven there (and so the build code of the projects).\n");
        sb.append("It only reads dependency lists; it builds nothing unless you allow it (jnav maven <dir> --compile).\n");
        if (scope == Scope.BUILDS && !inBuild && !targets.contains(start)) {
            sb.append("Builds that appear in ").append(start).append(" later are not covered; to cover them too: jnav trust \"")
                    .append(start).append("\" --folder\n");
        }
        boolean maven = false;
        for (BuildRoot b : builds) {
            sb.append("  ").append(b.label()).append(" build: ").append(b.dir()).append('\n');
            if (b.kind() != BuildRoot.Kind.MAVEN) continue;
            maven = true;
            for (String line : MavenSetup.detect(b.dir()).describe()) sb.append("    ").append(line).append('\n');
        }
        if (maven) sb.append("Detected automatically; to change: jnav maven <dir> --settings <file> (see jnav help).\n");
        return new Answer(0, sb.toString());
    }

    private static Answer refused(Path dir) {
        return new Answer(1, dir + " was not trusted: " + Trust.tooBroad(dir) + ", and trust covers everything below a directory.\n"
                + "Trust a project in it instead: jnav trust <project>. To trust it anyway, add --force.\n");
    }

    /**
     * Undoes {@link #trust} of the same directory: removes the entry of the directory; if it has none, those below it; if
     * there are none either, the root of the build the directory is in.
     */
    public static String untrust(Path dir) throws IOException {
        Path start = Trust.canonical(dir);
        List<Path> below = Trust.list().stream().filter(p -> Trust.canonical(p).startsWith(start)).toList();
        List<Path> removed = new ArrayList<>();
        if (Trust.remove(start)) {
            removed.add(start);
        } else if (!below.isEmpty()) {
            for (Path entry : below) {
                if (Trust.remove(entry)) removed.add(entry);
            }
        } else if (Files.isDirectory(start)) {
            BuildRoot enclosing = BuildDiscovery.enclosing(start);
            // a directory in a build that has builds of its own below it: trust would have taken those
            if (enclosing != null && BuildDiscovery.discover(start).contains(enclosing) && Trust.remove(enclosing.dir())) {
                removed.add(enclosing.dir());
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Path p : removed) sb.append("Removed: ").append(p).append('\n');
        if (removed.isEmpty()) sb.append("Not in the list: ").append(start).append('\n');
        List<Path> left = Trust.list().stream().filter(below::contains).toList();
        if (!left.isEmpty()) {
            sb.append("Still trusted below it (the same command again removes them too):\n");
            for (Path p : left) sb.append("  ").append(p).append('\n');
        }
        for (Path entry : Trust.list()) {
            if (start.startsWith(Trust.canonical(entry))) {
                sb.append("It is still trusted through ").append(entry).append(": jnav untrust ").append(Trust.quoted(entry)).append('\n');
            }
        }
        return sb.toString();
    }
}
