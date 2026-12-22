package dev.jnav.ops;

import dev.jnav.build.Artifact;
import dev.jnav.bytecode.ClassModel;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ClassRef;
import dev.jnav.index.Container;
import dev.jnav.workspace.Modules;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Several versions of a library in one workspace: its builds, or the modules of a build, do not agree. An answer is about one
 * of them, and must say so: an agent that works in a module with another one gets code that is not there.
 */
final class LibraryVersions {
    /** Versions named in an answer. */
    private static final int MAX_NAMED = 3;

    private LibraryVersions() {}

    /** Which version is shown, who uses the others and how to see them; and other jars with the same class. Empty if none. */
    static String note(Resolver rs, ClassRef ref) {
        ClassIndex ix = rs.index();
        Container shown = ref.container();
        List<Container> versions = others(ix, shown).stream().filter(v -> users(ix, v) > 0).toList();
        List<String> alsoIn = new ArrayList<>();
        for (ClassRef r : ix.refs(ref.binaryName())) {
            if (r.container() != shown && !versions.contains(r.container())) alsoIn.add(ix.where(r.container()));
        }
        StringBuilder sb = new StringBuilder();
        if (!versions.isEmpty() && !onlyShownIsUsedHere(rs, shown, versions)) {
            List<Container> all = new ArrayList<>(versions);
            all.add(shown);
            // builds that agree within themselves are named as such
            boolean modules = all.stream().anyMatch(v -> isUsedByModules(ix, v))
                    || uses(ix, all).stream().map(Container.Use::dir).distinct().count() == 1;
            List<Path> dirs = rs.modules().directories(uses(ix, versions));
            sb.append("NOTE: ");
            if (rs.modules().narrowed() && all.stream().allMatch(v -> rs.modules().users(ix.uses(v)) == 0)) {
                sb.append("this library is not used in ").append(rs.modules().chosenNames()).append(", other modules use different versions of it");
            } else {
                sb.append(modules ? "the modules of this project" : "the builds of this workspace").append(" use different versions of this library");
            }
            sb.append(". Shown: ").append(modules ? describe(rs, shown, ref) : shown.label())
                    .append(". Other: ").append(Lookup.firstOf(versions.stream().map(v -> describe(rs, v, ref)).toList(), MAX_NAMED)).append(".\n");
            if (modules) sb.append(passProjectDir("If your code is in one of those", dirs));
            else if (!dirs.isEmpty()) {
                List<String> names = dirs.stream().map(Path::toString).distinct().toList();
                sb.append("If your code belongs to another build, pass project_dir with its directory: ")
                        .append(String.join(" or ", names.stream().limit(3).toList()))
                        .append(names.size() > 3 ? " (or one of " + (names.size() - 3) + " more, see jnav status)" : "").append('\n');
            }
        }
        if (!alsoIn.isEmpty()) sb.append("Also in: ").append(Lookup.firstOf(alsoIn, MAX_NAMED)).append('\n');
        return sb.toString();
    }

    /**
     * Whether the member that the shown version does not have, declared or inherited, is in another one. A supertype may come
     * from another library, which has versions too. Empty if there is no other version.
     *
     * @param params parameter types that an overload must have, or null
     */
    static String elsewhere(Resolver rs, ClassRef ref, String member, List<String> params) throws IOException {
        List<Container> having = new ArrayList<>();
        List<Container> lacking = new ArrayList<>();
        search(rs, ref, member, params, having, lacking);
        String what = params == null ? "it" : "such an overload";
        if (!having.isEmpty()) {
            return (having.size() == 1 ? "Another version in this project has " : "Other versions in this project have ") + what + ": "
                    + Lookup.firstOf(having.stream().map(v -> describe(rs, v)).toList(), MAX_NAMED) + ".\n"
                    + passProjectDir("If your code is there", rs.modules().directories(uses(rs.index(), having)));
        }
        return lacking.isEmpty() ? "" : "The other versions in this project do not have " + what + " either: "
                + Lookup.firstOf(lacking.stream().map(Container::label).toList(), MAX_NAMED) + ".\n";
    }

    /** For a line of a list: {@code , but g:a:2, used by module c, has it}. Empty if no other version has the member. */
    static String elsewhereShort(Resolver rs, ClassRef ref, String member) throws IOException {
        List<Container> having = new ArrayList<>();
        search(rs, ref, member, null, having, new ArrayList<>());
        return having.isEmpty() ? "" : ", but " + describe(rs, having.get(0)) + ", has it";
    }

    private static void search(Resolver rs, ClassRef ref, String member, List<String> params, List<Container> having, List<Container> lacking)
            throws IOException {
        ClassIndex ix = rs.index();
        Set<Container> libraries = new LinkedHashSet<>();
        for (ClassModel c : rs.hierarchy(ClassModel.read(ref), 60)) libraries.add(c.ref.container());
        for (Container library : libraries) {
            for (Container version : others(ix, library)) {
                if (ix.uses(version).stream().allMatch(u -> u.rank() >= Artifact.OTHER)) continue; // only a tool of the build has it
                Resolver there = rs.with(version);
                ClassRef same = library == ref.container() ? in(ix, ref.binaryName(), version) : there.ref(ref.binaryName());
                if (same == null) continue;
                // its users have another version of the class itself, which is looked at on its own
                if (library != ref.container() && same.container() != ref.container()) continue;
                // a supertype may be in the same jar as the class, whatever the version of the library is
                if (there.hierarchy(ClassModel.read(same), 60).stream().noneMatch(c -> c.ref.container() == version)) continue;
                Resolver.MemberMatch found = there.findMember(same, member);
                boolean has = found != null && (params == null || !Resolver.filterByParams(found.methods(), params).isEmpty());
                (has ? having : lacking).add(version);
            }
        }
    }

    private static ClassRef in(ClassIndex ix, String binaryName, Container c) {
        for (ClassRef r : ix.refs(binaryName)) if (r.container() == c) return r;
        return null;
    }

    /** The other versions of the same library, those that most modules see first. */
    static List<Container> others(ClassIndex ix, Container shown) {
        String library = Artifact.library(shown.label());
        if (library == null) return List.of();
        List<Container> out = new ArrayList<>();
        for (Container c : ix.containers()) {
            // jars of one version, such as one for each operating system, are no versions
            if (!c.label().startsWith(library + ":") || c.label().equals(shown.label()) || !library.equals(Artifact.library(c.label()))) continue;
            out.add(c);
        }
        out.sort(Comparator.comparingInt((Container c) -> users(ix, c)).reversed());
        return out;
    }

    /** Modules, or builds whose modules are not known. None: only a tool of the build or a test uses it, next to another version. */
    private static int users(ClassIndex ix, Container c) {
        return ix.uses(c).stream().mapToInt(u -> u.modules() == null ? 1 : u.modules().size()).sum();
    }

    /** Then there is nothing to say: the answer is right for all modules that the start directory covers. */
    private static boolean onlyShownIsUsedHere(Resolver rs, Container shown, List<Container> versions) {
        ClassIndex ix = rs.index();
        return rs.modules().narrowed() && rs.modules().users(ix.uses(shown)) > 0
                && versions.stream().allMatch(v -> rs.modules().users(ix.uses(v)) == 0);
    }

    private static boolean isUsedByModules(ClassIndex ix, Container c) {
        return ix.uses(c).stream().anyMatch(u -> u.modules() != null && !u.modules().isEmpty());
    }

    private static List<Container.Use> uses(ClassIndex ix, List<Container> containers) {
        return containers.stream().flatMap(c -> ix.uses(c).stream()).toList();
    }

    /** {@code g:a:2, used by module c}, or with its builds if the modules are not known. */
    static String describe(Resolver rs, Container version) {
        ClassIndex ix = rs.index();
        return isUsedByModules(ix, version) ? version.label() + ", " + rs.modules().usedBy(ix.uses(version)) : ix.where(version);
    }

    private static String describe(Resolver rs, Container version, ClassRef asked) {
        return describe(rs, version) + (in(rs.index(), asked.binaryName(), version) == null ? ", without this class" : "");
    }

    private static String passProjectDir(String condition, List<Path> dirs) {
        return dirs.isEmpty() ? "" : condition + ", pass project_dir with its directory"
                + (dirs.size() == 1 ? ": " : ", for example ") + dirs.get(0) + "\n";
    }

    /** For the origin of a class that the version of its library which the modules use does not have: that version, else empty. */
    static String missingInUsedVersion(Resolver rs, ClassRef ref) {
        Container used = usedInstead(rs, ref.container());
        if (used == null || in(rs.index(), ref.binaryName(), used) != null) return "";
        return ", not in " + used.label() + ", which is used in " + (rs.modules().narrowed() ? rs.modules().chosenNames() : "the project's code");
    }

    /** The version of the library that the modules use, if it is not this one; null if they use this one or none. */
    static Container usedInstead(Resolver rs, Container c) {
        ClassIndex ix = rs.index();
        Modules modules = rs.modules();
        if (c.isJdk() || ix.uses(c).isEmpty() || modules.users(ix.uses(c)) > 0) return null;
        for (Container version : others(ix, c)) if (modules.users(ix.uses(version)) > 0) return version;
        return null;
    }

    /** Null if one of the modules of the answer uses it, or if it is not known who does. */
    static String notUsedHere(Resolver rs, Container c) {
        List<Container.Use> uses = rs.index().uses(c);
        Modules modules = rs.modules();
        if (!modules.narrowed() || modules.users(uses) > 0 || !isUsedByModules(rs.index(), c)) return null;
        return "Not used in " + modules.chosenNames() + "; " + modules.usedBy(uses) + ".\n";
    }
}
