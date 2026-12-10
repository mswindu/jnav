package dev.jnav.index;

/** Test access to package-private helpers of {@link Zips}. */
public final class ZipsAccess {
    private ZipsAccess() {}

    /** Closes every jar {@link Zips} keeps open: on Windows an open jar cannot be deleted by {@code @TempDir} cleanup. */
    public static void closeAll() {
        Zips.closeIdle(Long.MAX_VALUE);
    }
}
