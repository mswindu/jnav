package dev.jnav.workspace;

import dev.jnav.build.BuildRoot;
import dev.jnav.build.ResolvedBuild;
import dev.jnav.index.Container;
import dev.jnav.util.NetworkPaths;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The modules that an answer is for: the one the start directory of a workspace lies in, or all modules of its builds. Modules
 * of one build may compile for different Java releases and use different versions of a library, and what is true for one is
 * false for another.
 */
public final class Modules {
    /** Modules or builds named in a text; the rest are counted. */
    private static final int MAX_NAMES = 3;
    /** Of a workspace without builds. */
    public static final Modules NONE = new Modules(List.of(), List.of());

    /**
     * @param folder  see {@link ResolvedBuild.Module#folder}; null for a build whose modules are not known, which counts as one
     * @param release Java release that it compiles for, or null if unknown
     * @param hasCode false if it only holds others together
     */
    record Module(Build build, String folder, Integer release, boolean hasCode) {}

    /** @param release that of modules which do not say it: the lowest one of the others, or null if that tells nothing */
    record Build(Path dir, String name, Integer release) {}

    private final List<Module> all;
    private final List<Module> chosen;

    Modules(List<Module> all, List<Module> chosen) {
        this.all = all;
        this.chosen = chosen;
    }

    /** The modules of these builds that the directory {@code start} covers. */
    static Modules of(Path start, Map<Workspace.BuildState, ResolvedBuild> lists) {
        List<Module> all = new ArrayList<>();
        List<Module> chosen = new ArrayList<>();
        lists.forEach((state, list) -> {
            if (list == null) return;
            // Gradle knows the release of every Java module: without one it is Android, where the SDK decides, or no Java
            boolean known = list.modules() != null && state.root.kind() == BuildRoot.Kind.GRADLE;
            Build build = new Build(state.root.dir(), state.name, known ? null : list.javaRelease());
            List<Module> modules = modulesOf(build, list);
            all.addAll(modules);
            chosen.addAll(covered(modules, start));
        });
        return new Modules(all, chosen);
    }

    /** All modules of one build. */
    public static Modules of(Workspace.BuildState build) {
        ResolvedBuild list = build.result;
        return list == null ? NONE : of(build.root.dir(), Map.of(build, list));
    }

    private static List<Module> modulesOf(Build build, ResolvedBuild list) {
        if (list.modules() == null) return List.of(new Module(build, null, list.javaRelease(), true));
        List<Module> out = new ArrayList<>();
        for (ResolvedBuild.Module m : list.modules()) {
            // it had no code when the list was made, but the plugin is there: the first class may have been written since
            boolean hasCode = !m.empty() || m.javaRelease() != null && NetworkPaths.isDirectory(build.dir.resolve(m.folder()).resolve("src"));
            out.add(new Module(build, m.folder(), m.javaRelease(), hasCode));
        }
        return out;
    }

    /** All of them for the root of the build: from there an agent works on any module. */
    private static List<Module> covered(List<Module> modules, Path start) {
        Path root = modules.isEmpty() ? null : modules.get(0).build.dir;
        if (root == null || modules.get(0).folder == null || root.startsWith(start)) return modules;
        List<Module> below = new ArrayList<>();
        Module around = null;
        for (Module m : modules) {
            Path dir = dir(m);
            if (dir.equals(start) && m.hasCode) return List.of(m); // not those in its folder: they are modules of their own
            if (dir.startsWith(start)) below.add(m);
            else if (start.startsWith(dir) && (around == null || dir.startsWith(dir(around)))) around = m;
        }
        if (!below.isEmpty()) return below;
        return around == null || !around.hasCode ? modules : List.of(around);
    }

    private static Path dir(Module m) {
        return m.folder == null ? m.build.dir : m.build.dir.resolve(m.folder).normalize();
    }

    /** The start directory covers only a part of the modules. */
    public boolean narrowed() {
        return chosen.size() < all.size();
    }

    // ---- Java releases ----

    /** Those whose code is compiled for a known release. */
    private List<Module> rated() {
        return withCode().stream().filter(m -> m.release != null).toList();
    }

    /** In a new project no module has code yet: the first class is about to be written. */
    private List<Module> withCode() {
        List<Module> code = chosen.stream().filter(Module::hasCode).toList();
        return code.isEmpty() ? chosen : code;
    }

    /** If none of these modules says it, the lowest one of their builds; null if unknown. */
    public Integer lowestRelease() {
        return rated().stream().map(Module::release).min(Integer::compare).orElseGet(this::releaseOfBuilds);
    }

    public Integer highestRelease() {
        return rated().stream().map(Module::release).max(Integer::compare).orElseGet(this::releaseOfBuilds);
    }

    private Integer releaseOfBuilds() {
        return chosen.stream().map(m -> m.build.release).filter(Objects::nonNull).min(Integer::compare).orElse(null);
    }

    /** {@code the project compiles for Java 25}, {@code modules a, b compile for Java 25}: those with the highest release. */
    String compileForHighest() {
        Integer highest = highestRelease();
        List<Module> with = rated().stream().filter(m -> m.release.equals(highest)).toList();
        if (with.size() == rated().size() && !narrowed()) return "the project compiles for Java " + highest;
        if (with.isEmpty()) return "modules of the project compile for Java " + highest;
        return names(with) + (with.size() == 1 ? " compiles" : " compile") + " for Java " + highest;
    }

    /** {@code NOT available in Java 17, which this project compiles for}, or in which modules. Null if all have the API. */
    public String lackingShort(Integer since) {
        if (since == null) return null;
        List<Module> rated = rated();
        if (rated.isEmpty()) {
            Integer release = releaseOfBuilds();
            return release == null || release >= since ? null
                    : "NOT available in Java " + release + ", the lowest release that modules of this project compile for";
        }
        List<Module> lacking = rated.stream().filter(m -> m.release < since).toList();
        if (lacking.isEmpty()) return null;
        if (lacking.size() < withCode().size()) return "NOT available in " + releases(lacking);
        List<String> releases = lacking.stream().map(Module::release).distinct().sorted().map(String::valueOf).toList();
        if (releases.size() > 1) {
            return "NOT available in Java " + String.join(" or ", releases) + ", which the "
                    + (areBuilds(lacking) ? "builds" : "modules") + " of this project compile for";
        }
        String who = narrowed() ? names(lacking) + (lacking.size() == 1 ? " compiles" : " compile") : "this project compiles";
        return "NOT available in Java " + releases.get(0) + ", which " + who + " for";
    }

    /** {@link #lackingShort}, and who has it if some do. */
    public String lacking(Integer since) {
        String lacking = lackingShort(since);
        if (lacking == null) return null;
        List<Module> having = rated().stream().filter(m -> m.release >= since).toList();
        if (having.isEmpty()) return lacking;
        return lacking + "; available in " + releases(having) + ". Pass project_dir of the "
                + (areBuilds(rated()) ? "build" : "module") + " you are working in to see only its release";
    }

    /** {@code 17}, or {@code 11 (modules a, b), 17 (module c)} if they differ; null if unknown. */
    public String releases() {
        List<Module> rated = rated();
        if (rated.isEmpty()) return null;
        boolean allTheSame = rated.size() == withCode().size() && rated.stream().map(Module::release).distinct().count() == 1;
        if (allTheSame) return String.valueOf(rated.get(0).release);
        List<String> parts = new ArrayList<>();
        byRelease(rated).forEach((release, modules) -> parts.add(release + " (" + names(modules) + ")"));
        List<Module> unknown = withCode().stream().filter(m -> m.release == null).toList();
        if (!unknown.isEmpty()) parts.add("unknown (" + names(unknown) + ")");
        return String.join(", ", parts);
    }

    /** {@code modules a, b (Java 11), module c (Java 17)}. */
    private String releases(List<Module> modules) {
        List<String> parts = new ArrayList<>();
        byRelease(modules).forEach((release, those) -> parts.add(names(those) + " (Java " + release + ")"));
        return String.join(", ", parts);
    }

    private static Map<Integer, List<Module>> byRelease(List<Module> modules) {
        Map<Integer, List<Module>> out = new TreeMap<>();
        for (Module m : modules) out.computeIfAbsent(m.release, k -> new ArrayList<>()).add(m);
        return out;
    }

    // ---- versions of libraries ----

    /** How many of these modules use a jar that has these uses. */
    public int users(List<Container.Use> uses) {
        return using(chosen, uses).size();
    }

    private static List<Module> using(List<Module> modules, List<Container.Use> uses) {
        if (uses.isEmpty()) return List.of();
        return modules.stream().filter(m -> uses.stream().anyMatch(u -> uses(m, u))).toList();
    }

    private static boolean uses(Module m, Container.Use u) {
        return u.dir().equals(m.build.dir.toString()) && (u.modules() == null || u.modules().contains(m.folder));
    }

    /** Those of them that use the jar; if none does, others that do: for these the rest of the answer is right then. */
    public Modules usersOf(List<Container.Use> uses) {
        List<Module> here = using(chosen, uses);
        List<Module> users = here.isEmpty() ? using(all, uses) : here;
        return users.isEmpty() || users.size() == chosen.size() && !here.isEmpty() ? this : new Modules(all, users);
    }

    /** {@code used by modules a, b, c +4 more}: of all modules, not only the chosen ones. */
    public String usedBy(List<Container.Use> uses) {
        return "used by " + names(using(all, uses));
    }

    /** Directories to pass as project_dir to see the version of the library that has these uses; empty if none shows only it. */
    public List<Path> directories(List<Container.Use> uses) {
        boolean severalBuilds = all.stream().map(Module::build).distinct().count() > 1;
        List<Path> near = new ArrayList<>(); // in the folder of modules that the start directory covers
        List<Path> out = new ArrayList<>();
        for (Container.Use u : uses) {
            Path root = Path.of(u.dir());
            if (u.modules() == null && severalBuilds) out.add(root);
            if (u.modules() == null) continue;
            for (String folder : u.modules()) {
                boolean here = narrowed() && chosen.stream().anyMatch(m -> m.build.dir.equals(root) && folder.equals(m.folder));
                // the root stands for the whole build, and a module beside it belongs to another build when seen from its own folder
                if (here && chosen.size() == 1 || folder.isEmpty() || folder.startsWith("..")) continue;
                (here ? near : out).add(root.resolve(folder));
            }
        }
        near.addAll(out);
        return near;
    }

    // ---- names ----

    /** {@code module a}, {@code modules a, b, c +4 more}, {@code build x}; of several builds, those with all their modules as such. */
    String names(List<Module> modules) {
        Map<Build, List<Module>> byBuild = new LinkedHashMap<>();
        for (Module m : modules) byBuild.computeIfAbsent(m.build, k -> new ArrayList<>()).add(m);
        List<String> builds = new ArrayList<>();
        List<String> names = new ArrayList<>();
        byBuild.forEach((build, own) -> {
            if (isBuild(build, own)) builds.add(build.name);
            else for (Module m : own) names.add(name(m));
        });
        if (names.isEmpty()) return named("build", builds);
        return builds.isEmpty() ? named("module", names) : named("build", builds) + " and " + named("module", names);
    }

    /** All of them are builds that agree on the release. */
    private boolean areBuilds(List<Module> modules) {
        return byRelease(modules).values().stream().allMatch(same ->
                same.stream().allMatch(m -> isBuild(m.build, same.stream().filter(o -> o.build == m.build).toList())));
    }

    /** One of several builds with all its code, or one whose modules are not known. */
    private boolean isBuild(Build build, List<Module> own) {
        if (own.get(0).folder == null) return true;
        return all.stream().anyMatch(m -> m.build != build)
                && all.stream().filter(m -> m.build == build && m.hasCode).allMatch(own::contains);
    }

    private String name(Module m) {
        if (m.folder.isEmpty()) return m.build.name;
        return all.stream().anyMatch(o -> o.build != m.build) ? m.build.name + "/" + m.folder : m.folder;
    }

    private static String named(String what, List<String> names) {
        if (names.size() == 1) return what + " " + names.get(0);
        return what + "s " + String.join(", ", names.subList(0, Math.min(MAX_NAMES, names.size())))
                + (names.size() > MAX_NAMES ? " +" + (names.size() - MAX_NAMES) + " more" : "");
    }

    /** {@code module a}: what the start directory covers. */
    public String chosenNames() {
        return names(chosen);
    }
}
