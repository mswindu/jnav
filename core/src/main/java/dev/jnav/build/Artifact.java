package dev.jnav.build;

/**
 * One external jar of a build.
 *
 * @param coords  {@code group:artifact:version}; for a jar the build names by file, its path from the root of the build
 *                ({@code libs/x.jar}), or just its name if it lies elsewhere
 * @param jar     absolute path to the jar
 * @param sources absolute path to the sources jar, or null
 * @param rank    where the jar is available, lower is closer to main code: see {@link #scopeNote}
 * @param scope   the Gradle configuration or Maven scope that gave the rank
 * @param file    the build names the jar by file ({@code files('libs/x.jar')}), not through a repository: it may not
 *                exist (yet), and copies of the build may differ in that, see {@link ResolvedBuild#absentJars}
 */
public record Artifact(String coords, String jar, String sources, int rank, String scope, boolean file) {
    public Artifact(String coords, String jar, String sources, int rank, String scope) {
        this(coords, jar, sources, rank, scope, false);
    }

    /** On the compile classpath of main code (Gradle compileClasspath, Maven compile/provided/system). */
    public static final int MAIN_COMPILE = 0;
    public static final int MAIN_RUNTIME = 1;
    public static final int TEST_COMPILE = 2;
    public static final int TEST_RUNTIME = 3;
    public static final int OTHER_COMPILE = 4;
    public static final int OTHER_RUNTIME = 5;
    public static final int OTHER = 6;

    public Artifact withSources(String s) {
        return new Artifact(coords, jar, s, rank, scope, file);
    }

    /** On some classpath, as opposed to a configuration of a tool. */
    public boolean onClasspath() {
        return rank < OTHER;
    }

    /** Warning for code in the main source set, or null if the jar is on its compile classpath. */
    public static String scopeNote(int rank, String scope) {
        return switch (rank) {
            case MAIN_COMPILE -> null;
            case MAIN_RUNTIME -> "runtime only: NOT on the compile classpath of main code";
            case TEST_COMPILE, TEST_RUNTIME -> "test classpath only: NOT available to main code";
            case OTHER_COMPILE, OTHER_RUNTIME -> "only in " + scope + ": NOT available to main code";
            default -> "only in " + scope + " (not a compile classpath): NOT available to main code";
        };
    }
}
