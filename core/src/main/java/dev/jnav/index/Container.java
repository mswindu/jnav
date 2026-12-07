package dev.jnav.index;

import dev.jnav.build.Artifact;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/** A place classes come from: a dependency jar or the JDK. */
public abstract class Container {
    /** How a build uses this container. */
    public record Use(String dir, String build, int rank, String scope) {}

    /** Builds that use this container, by build root directory. */
    private final Map<String, Use> uses = new ConcurrentHashMap<>();

    public void used(String rootDir, String buildName, int rank, String scope) {
        uses.put(rootDir, new Use(rootDir, buildName, rank, scope));
    }

    public Collection<Use> uses() {
        return uses.values();
    }

    /** Display names of builds that use this container. */
    public Set<String> builds() {
        Set<String> out = new TreeSet<>();
        for (Use u : uses.values()) out.add(u.build());
        return out;
    }

    /** Warning if no build has this jar on the compile classpath of main code, else null. */
    public String scopeNote() {
        Use best = null;
        for (Use u : uses.values()) if (best == null || u.rank() < best.rank()) best = u;
        return best == null ? null : Artifact.scopeNote(best.rank(), best.scope());
    }

    /** {@code group:artifact:version} or {@code JDK 25}. */
    public abstract String label();

    public abstract boolean isJdk();

    /** Internal names ({@code a/b/C$D}) of all classes: the L0 table of contents. */
    public abstract List<String> classNames();

    /** Class file bytes, or null if absent. */
    public abstract byte[] readClass(String internalName) throws IOException;

    /** Text of a source file, or null if there is no source for it. */
    public abstract String readSource(String packagePath, String fileName) throws IOException;

    /** Where source text comes from ({@code sources.jar}, {@code src.zip}), or null if none. */
    public abstract String sourceOrigin();

    public abstract List<String> resourceNames();

    public abstract byte[] readResource(String path) throws IOException;

    /** Changes when the container content changes; used in cache keys. */
    public abstract String cacheId();

    /** True when the container could not be read (corrupt jar). */
    public boolean broken() {
        return false;
    }

    public String where() {
        Set<String> builds = builds();
        String s = builds.isEmpty() ? label() : label() + " (build: " + String.join(", ", builds) + ")";
        String scope = scopeNote();
        return scope == null ? s : s + " [" + scope + "]";
    }
}
