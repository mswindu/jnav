package dev.jnav.workspace;

import dev.jnav.build.ResolvedBuild;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Test access to {@link Workspaces} with the build tools replaced (tests must never run Gradle or Maven). */
public final class WorkspacesAccess {
    private WorkspacesAccess() {}

    /** What a fake build tool gives for a build root and its cache key. */
    public interface FakeTool {
        ResolvedBuild run(Path root, String key) throws IOException;
    }

    /** The next call looks at the project again, as it does some seconds after the last one. */
    public static void forgetLastCheck(Workspace ws) {
        ws.forgetLastCheck();
    }

    public static Workspaces with(FakeTool tool) {
        return new Workspaces(false, (root, key, work) -> tool.run(root.dir(), key));
    }

    /**
     * Workspaces whose builds that need a build tool resolve to an empty list once {@code release} is counted down
     * (at most 30 s): until then such a build stays "being resolved".
     */
    public static Workspaces waitingFor(CountDownLatch release) {
        return new Workspaces(false, (root, key, work) -> {
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ResolvedBuild(root.dir().toString(), key, System.currentTimeMillis(), List.of(), List.of(), null,
                    List.of(), null, null);
        });
    }
}
