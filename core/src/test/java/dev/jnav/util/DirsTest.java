package dev.jnav.util;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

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
    void otherPathsAreLeftAsTheyAre() {
        for (String p : new String[] {"", ".", "a/~", "~user/x", "~x", "./~", "app", "/abs/path", "~~/x"}) {
            assertEquals(Path.of(p), Dirs.userPath(p), p);
        }
        if (Dirs.isWindows()) assertEquals(Path.of("C:\\x"), Dirs.userPath("C:\\x"));
    }
}
