package dev.jnav.build;

import java.util.ArrayList;
import java.util.List;

/**
 * Result of dependency resolution for one build.
 *
 * @param artifacts   external jars, ordered by rank
 * @param failures    configurations or modules that could not be resolved (search is incomplete)
 * @param error       null on success; reason when the build tool failed entirely
 * @param notes       facts about how the list was obtained, shown in the status report
 * @param javaRelease lowest Java release the build compiles for (release/target/toolchain), or null if unknown
 * @param hint        what the user can do about failures (e.g. which settings.xml to pass), or null
 * @param realRoot    the root with links resolved when the list was stored (build tools report real paths), or null
 * @param local       the list depends on files outside the root that the cache key does not cover: it is served
 *                    only to the root that resolved it
 */
public record ResolvedBuild(String root, String key, long timestamp, List<Artifact> artifacts,
                            List<String> failures, String error, List<String> notes, Integer javaRelease, String hint,
                            String realRoot, boolean local) {
    public ResolvedBuild(String root, String key, long timestamp, List<Artifact> artifacts, List<String> failures,
                         String error, List<String> notes, Integer javaRelease, String hint) {
        this(root, key, timestamp, artifacts, failures, error, notes, javaRelease, hint, null, false);
    }

    ResolvedBuild withNote(String note) {
        List<String> all = new ArrayList<>(notes);
        all.add(note);
        return new ResolvedBuild(root, key, timestamp, artifacts, failures, error, all, javaRelease, hint, realRoot, local);
    }

    ResolvedBuild withHint(String other) {
        return new ResolvedBuild(root, key, timestamp, artifacts, failures, error, notes, javaRelease, other, realRoot, local);
    }

    /** A build without external dependencies is a valid result; a failed run with nothing found is not. */
    public boolean usable() {
        return artifacts != null && (error == null || !artifacts.isEmpty());
    }

    /** Some configurations or modules failed: the list may be incomplete, e.g. because a repository was down. */
    public boolean partial() {
        return failures != null && !failures.isEmpty();
    }
}
