package dev.jnav.index;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdkApiTest {
    @Test
    void membersAndClassesNewerThanTheTargetRelease() {
        JdkApi api = JdkApi.get();
        assumeTrue(api.available() && api.current() >= 22, "needs a JDK 22+ with lib/ct.sym");
        assertEquals(21, api.methodSince("java/util/List", "reversed", "()Ljava/util/List;", 17));
        assertNull(api.methodSince("java/util/List", "reversed", "()Ljava/util/List;", 21));
        assertNull(api.methodSince("java/util/List", "of", "(Ljava/lang/Object;)Ljava/util/List;", 17));
        // inherited from a supertype in the target release: available
        assertNull(api.methodSince("java/util/ArrayList", "stream", "()Ljava/util/stream/Stream;", 17));
        assertEquals(22, api.methodSince("java/util/stream/Stream", "gather", "(Ljava/util/stream/Gatherer;)Ljava/util/stream/Stream;", 17));
        assertEquals(21, api.classSinceAfter("java/util/SequencedCollection", 17));
        assertNull(api.classSinceAfter("java/util/List", 17));
        assertNull(api.classSinceAfter("jdk/internal/misc/Unsafe", 17)); // internals have no history: no claim
        assertEquals('H', JdkApi.releaseChar(17));
        assertEquals(25, JdkApi.release('P'));
    }
}
