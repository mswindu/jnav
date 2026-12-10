package dev.jnav.source;

import java.util.concurrent.TimeUnit;

/** Test access to {@link Decompiler}: a stand-in for Vineflower, and a clean state between tests. */
public final class DecompilerAccess {
    private DecompilerAccess() {}

    /** Decompiles a class to text; {@code container} is the jar's label. */
    public interface Engine {
        String decompile(String container, String topInternal) throws Exception;
    }

    public static void use(Engine e) {
        Decompiler.engine = (c, top, names) -> {
            try {
                return e.decompile(c.label(), top);
            } catch (RuntimeException | Error x) {
                throw x;
            } catch (Exception x) {
                throw new IllegalStateException(x);
            }
        };
    }

    /**
     * Vineflower back, after every run a test started has ended (each holds a permit until then): the decompiler is
     * shared by the process, a test must not leave it busy for the next one.
     */
    public static void reset() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (Decompiler.freePermits() < Decompiler.MAX_RUNNING && System.nanoTime() < deadline) Thread.sleep(20);
        Decompiler.engine = Decompiler.VINEFLOWER;
        // more than MAX_RUNNING would be a permit released twice
        if (Decompiler.freePermits() != Decompiler.MAX_RUNNING) {
            throw new IllegalStateException(Decompiler.freePermits() + " free decompiler permits, expected " + Decompiler.MAX_RUNNING);
        }
    }

    public static int freePermits() {
        return Decompiler.freePermits();
    }
}
