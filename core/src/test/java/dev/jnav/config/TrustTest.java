package dev.jnav.config;

import dev.jnav.util.Dirs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The trusted list is one file for the whole test run: each test removes what it added, checks only its own
 * entries, and trusts only directories with no builds below them (a trusted build would run real Gradle/Maven).
 */
class TrustTest {
    @TempDir
    Path dir;

    @Test
    void trustedDirectoryCoversItsSubdirectoriesButNotItsSiblings() throws IOException {
        Path trusted = Files.createDirectories(dir.resolve("trusted"));
        Path module = Files.createDirectories(trusted.resolve("module"));
        Path sibling = Files.createDirectories(dir.resolve("trusted-other"));
        try {
            // real paths: macOS temp dirs are links into /private/var, Windows may give short 8.3 names
            assertEquals(trusted.toRealPath(), Trust.add(trusted));
            assertTrue(Trust.list().contains(trusted.toRealPath()), Trust.list().toString());
            assertTrue(Trust.isTrusted(trusted));
            assertTrue(Trust.isTrusted(module));
            assertFalse(Trust.isTrusted(sibling));
            assertFalse(Trust.isTrusted(dir));
        } finally {
            Trust.remove(trusted);
        }
    }

    @Test
    void removedDirectoryIsNoLongerTrusted() throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Trust.add(project);
        try {
            assertTrue(Trust.remove(project));
            assertFalse(Trust.isTrusted(project));
            assertFalse(Trust.list().contains(project.toRealPath()), Trust.list().toString());
            assertFalse(Trust.remove(project));
        } finally {
            Trust.remove(project);
        }
    }

    /** The directories exist, as in real life: only then are links and short 8.3 names in their paths resolved. */
    private String tooBroad(Path d) throws IOException {
        Path home = Files.createDirectories(dir.resolve("users").resolve("me"));
        Files.createDirectories(home.resolve("OneDrive - Corp"));
        Files.createDirectories(dir.resolve("tmp"));
        Files.createDirectories(d);
        return Trust.tooBroad(d, home, dir.resolve("tmp"), List.of(home.resolve("OneDrive - Corp")));
    }

    @Test
    void foldersThatHoldEverythingAreTooBroad() throws IOException {
        Path home = dir.resolve("users").resolve("me");
        Path oneDrive = home.resolve("OneDrive - Corp");
        for (Path d : List.of(home, home.getParent(), dir, dir.getRoot(), home.resolve("Desktop"), home.resolve("Documents"),
                home.resolve("Downloads"), oneDrive, oneDrive.resolve("Documents"), dir.resolve("tmp"))) {
            assertNotNull(tooBroad(d), d.toString());
        }
    }

    @Test
    void aDriveIsQuotedWithoutABackslashBeforeTheQuote() {
        assertFalse(Trust.quoted(dir.getRoot()).contains("\\"), Trust.quoted(dir.getRoot()));
        assertEquals("\"" + dir + "\"", Trust.quoted(dir));
    }

    @Test
    void aProjectOrAFolderOfProjectsIsNotTooBroad() throws IOException {
        Path home = dir.resolve("users").resolve("me");
        for (Path d : List.of(home.resolve("work"), home.resolve("shop"), home.resolve("Desktop").resolve("shop"),
                home.resolve("OneDrive - Corp").resolve("Documents").resolve("shop"), dir.resolve("tmp").resolve("shop"),
                dir.resolve("users").resolve("other"))) {
            assertNull(tooBroad(d), d.toString());
        }
    }

    @Test
    void theHomeDirectoryIsTrustedOnlyWhenForced() throws IOException {
        Path home = Files.createDirectories(Dirs.home()); // a directory under target/, see core/pom.xml
        IOException e = assertThrows(IOException.class, () -> Trust.add(home));
        assertTrue(e.getMessage().contains(home.toRealPath().toString()), e.getMessage());
        assertFalse(Trust.isTrusted(home));
        try {
            Trust.addEvenIfTooBroad(home);
            assertTrue(Trust.isTrusted(home));
        } finally {
            Trust.remove(home);
        }
    }
}
