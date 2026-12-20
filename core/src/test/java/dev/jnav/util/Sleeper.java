package dev.jnav.util;

import java.nio.file.Files;
import java.nio.file.Path;

/** A program for {@link ProcTest}: writes its process id into the file {@code pid} of its directory and goes on for two minutes. */
public final class Sleeper {
    private Sleeper() {}

    public static void main(String[] args) throws Exception {
        Path tmp = Files.writeString(Path.of("pid.tmp"), String.valueOf(ProcessHandle.current().pid()));
        Files.move(tmp, Path.of("pid"));
        Thread.sleep(120_000);
    }
}
