package dev.jnav.mcp;

import dev.jnav.util.Log;

import java.util.function.LongSupplier;

/**
 * Collects garbage after an answer, while the agent thinks about it. Left alone, JDK 25 rather grows its heap than
 * collects the old generation: a server with 100 MB of live data took up to 470 MB after twenty lookups in large classes, and
 * kept them while idle. The memory goes back to the system with the heap flags that the launcher sets there.
 */
final class HeapCleanup {
    private static final long MB = 1024 * 1024;

    private final LongSupplier used;
    private final Runnable collect;
    private int running;
    /** Less than this is not worth the pause (about 0.1 s). First: an index of a few hundred jars and as much garbage. */
    private long worthAbove = 192 * MB;

    HeapCleanup() {
        this(() -> Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(), System::gc);
    }

    /** Tests: numbers instead of the real heap. */
    HeapCleanup(LongSupplier used, Runnable collect) {
        this.used = used;
        this.collect = collect;
    }

    synchronized void callArrived() {
        running++;
    }

    /** Call after the answer was sent. Does nothing while other calls run: the pause would delay them. */
    synchronized void callAnswered() {
        running--;
        long before = used.getAsLong();
        if (running > 0 || before < worthAbove) return;
        long start = System.nanoTime();
        collect.run();
        long live = used.getAsLong();
        worthAbove = 2 * live + 64 * MB;
        Log.info("heap cleaned: " + before / MB + " -> " + live / MB + " MB in " + (System.nanoTime() - start) / 1_000_000 + " ms");
    }
}
