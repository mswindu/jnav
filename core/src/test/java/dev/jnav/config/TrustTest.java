package dev.jnav.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
