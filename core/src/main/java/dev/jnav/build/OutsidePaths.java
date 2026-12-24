package dev.jnav.build;

import dev.jnav.util.NetworkPaths;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Paths outside a build that its build files refer to. The cache key covers only files inside the build, and copies
 * of a build (git worktrees, clones) share its cached jar list: when the build files reach outside, the target goes
 * into the key, so copies that see different files there do not share. A heuristic over the text: a false alarm only
 * costs the sharing, a miss serves one copy the list of another.
 */
final class OutsidePaths {
    /** Added instead of a target when the target cannot be computed: the key is then tied to the build's own path. */
    static final String UNKNOWN = "<unknown>";

    /** A relative path with {@code ..} in quotes or as the text of an XML element: {@code "../lib"}, {@code >..<}. */
    private static final Pattern QUOTED = Pattern.compile("[\"'>]\\s*(\\.\\.(?:[/\\\\][^\"'<>\\r\\n]*)?)\\s*[\"'<]");
    /** The same in files without quotes ({@code .mvn/maven.config}, {@code gradle.properties}): {@code -s ../s.xml}. */
    private static final Pattern BARE = Pattern.compile("(?:^|[\\s=])(\\.\\.(?:[/\\\\]\\S*)?)", Pattern.MULTILINE);
    /** {@code $rootDir/../x}, {@code ${project.basedir}/../x}, {@code ${maven.multiModuleProjectDirectory}/..}. */
    private static final Pattern FROM_VARIABLE = Pattern.compile(
            "(rootDir|projectDir|basedir|Directory)\\}?\\s*[/\\\\](\\.\\.(?:[/\\\\][^\"'<>\\s]*)?)");
    /** In a subproject's script, a path from the root: {@code new File(rootDir, '../x')}, {@code rootProject.file('../x')}. */
    private static final Pattern FROM_ROOT = Pattern.compile(
            "(?:rootDir|rootProject|settingsDir\\w*)[^\"'\\r\\n;]{0,80}[\"'](\\.\\.(?:[/\\\\][^\"'\\r\\n]*)?)[\"']");
    /** Targets jnav does not compute: the parent of the build's directory, the working directory, profiles switched by files. */
    private static final Pattern UNCOMPUTABLE = Pattern.compile(
            "(?:rootDir|projectDir|settingsDir|(?:project|settings)Directory\\.asFile)\\.(?:parentFile|parent)\\b"
                    + "|\\$\\{user\\.dir}|\\$\\{project\\.parent\\.basedir}"
                    + "|<activation>(?:(?!</activation>).)*<file>", Pattern.DOTALL);
    /** Text and data among the files of a build ({@code build-logic/README.md}): dots there are no paths. */
    private static final Pattern NO_PATHS = Pattern.compile(".*\\.(?:md|adoc|txt|html|json|ya?ml|sh|bat)");
    private static final Pattern PARENT = Pattern.compile("<parent>(.*?)</parent>", Pattern.DOTALL);
    private static final Pattern RELATIVE_PATH = Pattern.compile("<relativePath\\s*(/>|>\\s*</relativePath>|>)");

    private OutsidePaths() {}

    /**
     * The targets outside the build that a file refers to.
     *
     * @param parentPom what Maven takes as the parent if there is such a file, or null
     */
    record Found(Set<String> targets, Path parentPom) {
        private static final Found NONE = new Found(Set.of(), null);

        void addTo(Set<String> out) {
            out.addAll(targets);
            if (parentPom != null && NetworkPaths.isFile(parentPom)) out.add(parentPom.toString());
        }
    }

    /** What {@code file} says in {@code text}; the file system is not asked, see {@link BuildFile}. */
    static Found of(Path root, Path file, String text) {
        if (text.indexOf('\0') >= 0) return Found.NONE; // a binary file (the Maven wrapper jar, classes in buildSrc)
        String name = file.getFileName().toString();
        if (NO_PATHS.matcher(name).matches()) return Found.NONE;
        boolean pom = name.equals("pom.xml") || name.endsWith(".xml") && text.contains("<project");
        // Gradle resolves paths against the project of the script, Maven against the pom's directory. Other scripts
        // (applied files, convention plugins in buildSrc) may run for any project: the root is the base that reaches
        // highest, so it finds the most.
        Path base = pom || isProjectScript(name) ? file.getParent() : root;
        if (UNCOMPUTABLE.matcher(text).find()) return new Found(Set.of(UNKNOWN), null);
        Set<String> out = new HashSet<>();
        boolean quoted = pom || name.endsWith(".gradle") || name.endsWith(".kts") || name.endsWith(".toml")
                || name.endsWith(".xml") || name.endsWith(".java") || name.endsWith(".groovy") || name.endsWith(".kt");
        Matcher m = (quoted ? QUOTED : BARE).matcher(text);
        while (m.find()) add(root, base, m.group(1), out);
        if (!base.equals(root)) {
            Matcher r = FROM_ROOT.matcher(text);
            while (r.find()) add(root, root, r.group(1), out);
        }
        Matcher v = FROM_VARIABLE.matcher(text);
        while (v.find()) {
            String var = v.group(1);
            Path from = var.equals("projectDir") || var.equals("basedir") ? base : root;
            add(root, from, v.group(2), out);
        }
        return new Found(Set.copyOf(out), pom ? defaultParent(root, base, text) : null);
    }

    /**
     * Maven's default for a parent without {@code <relativePath>} is {@code ../pom.xml}, if there is one (else the repository's);
     * an empty element means "none". Null also if it lies inside the build.
     */
    private static Path defaultParent(Path root, Path folder, String text) {
        Matcher p = PARENT.matcher(text);
        if (!p.find() || RELATIVE_PATH.matcher(p.group(1)).find() || folder.getParent() == null) return null;
        Path parent = folder.resolveSibling("pom.xml").normalize();
        return parent.startsWith(root) ? null : parent;
    }

    private static boolean isProjectScript(String name) {
        return name.equals("build.gradle") || name.equals("build.gradle.kts")
                || name.equals("settings.gradle") || name.equals("settings.gradle.kts");
    }

    private static void add(Path root, Path base, String relative, Set<String> out) {
        try {
            Path target = base;
            for (String part : relative.split("[/\\\\]+")) {
                if (part.isEmpty() || part.equals(".")) continue;
                target = part.equals("..") ? target.getParent() : target.resolve(part);
                if (target == null) {
                    out.add(UNKNOWN);
                    return;
                }
            }
            target = target.normalize();
            if (!target.startsWith(root)) out.add(target.toString());
        } catch (InvalidPathException e) {
            out.add(UNKNOWN);
        }
    }
}
