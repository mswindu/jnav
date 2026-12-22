package dev.jnav.index;

import java.io.IOException;
import java.util.List;

/**
 * A place classes come from: a dependency jar or the JDK. One object per jar file and coordinates for the whole
 * process, shared by workspaces of different projects: which builds use it belongs to each workspace's
 * {@link ClassIndex}, not here.
 */
public abstract class Container {
    /**
     * How a build uses this container.
     *
     * @param dir   build root directory, the key of a build
     * @param build display name of the build in its workspace
     * @param rank  see {@link dev.jnav.build.Artifact#scopeNote}
     * @param scope the Gradle configuration or Maven scope that gave the rank, {@code ?} if unknown
     * @param modules folders of the modules whose code sees it, see
     *                {@link dev.jnav.build.Artifact#modules}; null if the modules are not known
     */
    public record Use(String dir, String build, int rank, String scope, List<String> modules) {}

    /** {@code group:artifact:version} or {@code JDK 25}. */
    public abstract String label();

    public abstract boolean isJdk();

    /** Internal names ({@code a/b/C$D}) of all classes: the L0 table of contents. */
    /**
     * The same list object until the container is re-read (a jar changed on disk): {@link ClassIndex#isCurrent}
     * compares by reference, so a new list on every call would rebuild the index at every check.
     */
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
}
