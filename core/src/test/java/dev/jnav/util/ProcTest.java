package dev.jnav.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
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
        Path cmd = Path.of(Proc.toolCommand(dir, dir.resolve("gradlew.bat"), "gradle").get(0));
        assertTrue(cmd.isAbsolute() && Files.isRegularFile(cmd), cmd.toString());
    }

    @Test
    void aWrapperInAFolderAboveIsStarted() {
        Path project = dir.resolve("samples/one");
        assertEquals(Dirs.isWindows() ? ".\\..\\..\\gradlew" : dir + "/gradlew", Proc.wrapperPath(project, dir.resolve("gradlew")));
        assertEquals(Dirs.isWindows() ? ".\\gradlew" : "gradlew", Proc.wrapperPath(project, project.resolve("gradlew")));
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

    private List<String> script(String windows, String unix) throws IOException {
        if (Dirs.isWindows()) {
            Files.writeString(dir.resolve("tool.bat"), "@echo off\r\n" + windows + "\r\n");
            return new ArrayList<>(List.of(Proc.cmdExe(), "/c", ".\\tool.bat"));
        }
        Files.writeString(dir.resolve("tool"), "#!/bin/sh\n" + unix + "\n");
        return new ArrayList<>(List.of("sh", "tool"));
    }

    /** mvnw and gradlew start a JVM of their own: stopping the script alone would leave it running. */
    @Test
    void aToolThatTakesTooLongIsStoppedWithWhatItStarted() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classes = Path.of(Sleeper.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String call = "\"" + java + "\" -cp \"" + classes + "\" " + Sleeper.class.getName();
        // a command after it: a shell may otherwise become the last program it starts
        Proc.Result r = Proc.run(script(call + "\r\necho done", call + "\necho done"), dir, dir.resolve("tool.log"), Duration.ofSeconds(6));
        assertTrue(r.timedOut());
        assertFalse(r.ok());
        assertTrue(Files.exists(dir.resolve("pid")), "the child did not start in time: " + r.output());
        long pid = Long.parseLong(Files.readString(dir.resolve("pid")));
        for (int i = 0; i < 100 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false); i++) Thread.sleep(50);
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "process " + pid + " still runs");
        // Windows lets go of the files of an ended process a little later; a process left over would keep the log open
        for (int i = 0; i < 200 && Files.exists(dir.resolve("tool.log")); i++) {
            try {
                Files.delete(dir.resolve("tool.log"));
            } catch (IOException e) {
                Thread.sleep(50);
            }
        }
        assertFalse(Files.exists(dir.resolve("tool.log")), "something still writes to the log");
    }

    /** In MCP mode stdin carries the protocol: a tool that asks a question must get the end of input, not a message. */
    @Test
    void aToolThatReadsItsInputGetsNone() throws IOException {
        Proc.Result r = Proc.run(script("\"%SystemRoot%\\System32\\findstr.exe\" \"^\"\r\necho read", "cat\necho read"), dir, dir.resolve("tool.log"), Duration.ofSeconds(30));
        assertFalse(r.timedOut());
        assertEquals("read", r.output().strip());
    }
}
