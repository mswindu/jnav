package dev.jnav.util;

/** Test access to package-private helpers of {@link Proc}. */
public final class ProcAccess {
    private ProcAccess() {}

    public static String masked(String arg) {
        return Proc.masked(arg);
    }
}
