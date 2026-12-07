package dev.jnav.build;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClasspathCacheTest {
    @Test
    void threadsOfOneProcessTakeTheLockInTurn() throws Exception {
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxInside = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread t = new Thread(() -> {
                try {
                    ClasspathCache.withLock("test-lock-" + ProcessHandle.current().pid(), () -> {
                        maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                        Thread.sleep(50);
                        inside.decrementAndGet();
                        return null;
                    });
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e); // OverlappingFileLockException before the fix
                    }
                }
            });
            ts.add(t);
            t.start();
        }
        for (Thread t : ts) t.join();
        assertEquals(List.of(), errors);
        assertEquals(1, maxInside.get());
    }
}
