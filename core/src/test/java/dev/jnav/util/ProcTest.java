package dev.jnav.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcTest {
    @TempDir
    Path dir;

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void cmdIsStartedByItsFullPath() throws IOException {
        // by name Windows would take a cmd.exe from the directory the agent started jnav in
        Files.writeString(dir.resolve("gradlew.bat"), "");
        Path cmd = Path.of(Proc.toolCommand(dir, "gradlew", "gradlew.bat", "gradle").get(0));
        assertTrue(cmd.isAbsolute() && Files.isRegularFile(cmd), cmd.toString());
    }

    @Test
    void credentialsInTheOutputOfABuildToolAreHiddenInItsLogToo() throws IOException {
        List<String> echo = Dirs.isWindows() ? List.of("cmd.exe", "/c", "echo") : List.of("echo");
        List<String> cmd = new java.util.ArrayList<>(echo);
        cmd.add("http://bob:S3cretPw@h/x");
        Path log = dir.resolve("tool.log");
        Proc.Result r = Proc.run(cmd, dir, log, Duration.ofSeconds(30));
        assertEquals("http://***@h/x", r.output().strip());
        assertFalse(Files.readString(log).contains("S3cretPw"));
    }
}
