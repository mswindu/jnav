package dev.jnav.mcp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HeapCleanupTest {
    private static final long MB = 1024 * 1024;

    /** A heap where this much is live; what calls add to it is garbage. */
    private long live = 60 * MB;
    private long used = live;
    private int collections;
    private final HeapCleanup cleanup = new HeapCleanup(() -> used, () -> {
        used = live;
        collections++;
    });

    private void call(long garbage) {
        cleanup.callArrived();
        used += garbage;
        cleanup.callAnswered();
    }

    @Test
    void littleGarbageIsLeft() {
        for (int i = 0; i < 5; i++) call(20 * MB);
        assertEquals(0, collections);
    }

    @Test
    void muchGarbageIsCollectedAfterTheAnswer() {
        call(300 * MB);
        assertEquals(1, collections);
        call(10 * MB);
        assertEquals(1, collections, "collected again for 10 MB");
        call(300 * MB);
        assertEquals(2, collections);
    }

    /** Calls in parallel: a pause after the first answer would delay the others. */
    @Test
    void nothingIsCollectedWhileAnotherCallRuns() {
        cleanup.callArrived();
        call(300 * MB);
        assertEquals(0, collections);
        cleanup.callAnswered();
        assertEquals(1, collections);
    }

    /** A large project: a heap full of live data must not be collected after every call. */
    @Test
    void whatIsLiveIsNotTakenForGarbage() {
        live = used = 500 * MB;
        for (int i = 0; i < 10; i++) call(20 * MB);
        assertEquals(1, collections);
    }
}
