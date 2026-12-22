package dev.jnav.build;

import dev.jnav.config.Trust;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BuildRootTest {
    @TempDir
    Path dir;

    private static String wrapperOf(Path project) {
        Path script = BuildRoot.wrapper(project, "gradlew", "gradlew");
        return script == null ? null : script.getParent().getFileName().toString();
    }

    /** The script above is a program of a directory that the user may not have allowed to run anything. */
    @Test
    void theWrapperOfAFolderAboveNeedsTrust() throws IOException {
        Path sample = Files.createDirectories(dir.resolve("app/samples/one"));
        Files.writeString(dir.resolve("app/gradlew"), "");
        assertNull(wrapperOf(sample));
        Trust.add(dir.resolve("app"));
        try {
            assertEquals("app", wrapperOf(sample));
        } finally {
            Trust.remove(dir.resolve("app"));
        }
    }

    @Test
    void theOwnWrapperComesFirst() throws IOException {
        Path sample = Files.createDirectories(dir.resolve("app/one"));
        Files.writeString(dir.resolve("app/gradlew"), "");
        Files.writeString(sample.resolve("gradlew"), "");
        assertEquals("one", wrapperOf(sample));
    }
}
