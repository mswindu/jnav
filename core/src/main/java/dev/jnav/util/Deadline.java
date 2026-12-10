package dev.jnav.util;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * The time by which the current request must be answered: MCP clients give up on a call after about a minute, so
 * long waits inside it (dependency resolution, decompilation) take what is left instead of their own full timeout.
 * Set per request thread by the MCP server; none in the CLI, where the full timeouts apply. Not inherited by threads
 * the request starts: a decompilation that outlives its caller has no deadline of its own.
 */
public final class Deadline {
    private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();

    private Deadline() {}

    /** Runs {@code action} with a deadline at {@code nanoTime} ({@link System#nanoTime}); an earlier outer one stays. */
    public static <T> T call(long nanoTime, Supplier<T> action) {
        Long outer = CURRENT.get();
        CURRENT.set(outer != null && outer - nanoTime < 0 ? outer : nanoTime);
        try {
            return action.get();
        } finally {
            if (outer == null) CURRENT.remove();
            else CURRENT.set(outer);
        }
    }

    /** {@code full}, or less if the deadline of the current request comes sooner (zero once it has passed). */
    public static Duration atMost(Duration full) {
        Long d = CURRENT.get();
        if (d == null) return full;
        long left = Math.max(0, d - System.nanoTime());
        return left < full.toNanos() ? Duration.ofNanos(left) : full;
    }

    public static boolean isSet() {
        return CURRENT.get() != null;
    }
}
