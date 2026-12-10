package dev.jnav.util;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeadlineTest {
    private static final Duration FULL = Duration.ofSeconds(20);

    private static long in(Duration d) {
        return System.nanoTime() + d.toNanos();
    }

    @Test
    void withoutADeadlineTheFullWaitApplies() {
        assertFalse(Deadline.isSet());
        assertEquals(FULL, Deadline.atMost(FULL));
    }

    @Test
    void aDeadlineShortensWaitsAndEndsWithTheCall() {
        Duration inside = Deadline.call(in(Duration.ofSeconds(1)), () -> Deadline.atMost(FULL));
        assertTrue(inside.compareTo(Duration.ofSeconds(1)) <= 0, inside.toString());
        // pooled threads run the next call: nothing may stay behind
        assertFalse(Deadline.isSet());
        assertEquals(FULL, Deadline.atMost(FULL));
    }

    @Test
    void aCallThatThrowsLeavesNoDeadlineBehind() {
        assertThrows(IllegalStateException.class, () -> Deadline.call(in(Duration.ofSeconds(1)), () -> {
            throw new IllegalStateException("bad request");
        }));
        assertFalse(Deadline.isSet());
    }

    @Test
    void aPassedDeadlineLeavesNoWait() {
        assertEquals(Duration.ZERO, Deadline.call(System.nanoTime() - 1_000, () -> Deadline.atMost(FULL)));
    }

    @Test
    void theEarlierOfNestedDeadlinesApplies() {
        Deadline.call(in(Duration.ofMillis(500)), () -> {
            Duration nested = Deadline.call(in(Duration.ofSeconds(10)), () -> Deadline.atMost(FULL));
            assertTrue(nested.compareTo(Duration.ofMillis(500)) <= 0, nested.toString());
            Duration after = Deadline.atMost(FULL);
            assertTrue(after.compareTo(Duration.ofMillis(500)) <= 0, after.toString());
            return null;
        });
        assertFalse(Deadline.isSet());
    }
}
