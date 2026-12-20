package dev.jnav.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DirsTest {
    private static final Path HOME = Dirs.home();

    @Test
    void aLeadingTildeIsTheHomeDirectory() {
        // PowerShell and cmd pass ~ to programs as is, so jnav expands it itself
        assertEquals(HOME, Dirs.userPath("~"));
        assertEquals(HOME.resolve("work").resolve("my-workspace"), Dirs.userPath("~/work/my-workspace"));
        assertEquals(HOME.resolve("my dir"), Dirs.userPath("~/my dir"));
        assertEquals(HOME, Dirs.userPath("~/"));
    }

    @Test
    void aTildeWithABackslashIsTheHomeDirectoryOnlyOnWindows() {
        if (Dirs.isWindows()) assertEquals(HOME.resolve("work").resolve("app"), Dirs.userPath("~\\work\\app"));
        else assertEquals(Path.of("~\\x"), Dirs.userPath("~\\x")); // a backslash is part of a file name there
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void jnavsDirectoriesAreClosedToOtherUsers(@TempDir Path dir) throws IOException {
        Path existing = Files.createDirectories(dir.resolve("cache"));
        Files.setPosixFilePermissions(existing, PosixFilePermissions.fromString("rwxr-xr-x"));
        for (Path p : new Path[] {existing, dir.resolve("new").resolve("config")}) {
            Dirs.createPrivate(p);
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(p)), p.toString());
        }
    }

    @Test
    void otherPathsAreLeftAsTheyAre() {
        for (String p : new String[] {"", ".", "a/~", "~user/x", "~x", "./~", "app", "/abs/path", "~~/x"}) {
            assertEquals(Path.of(p), Dirs.userPath(p), p);
        }
        if (Dirs.isWindows()) assertEquals(Path.of("C:\\x"), Dirs.userPath("C:\\x"));
    }
}
