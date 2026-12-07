package dev.jnav.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ZipsTest {
    @TempDir
    Path dir;

    private static void jar(Path p, String content) throws IOException {
        try (OutputStream o = Files.newOutputStream(p); ZipOutputStream z = new ZipOutputStream(o)) {
            z.putNextEntry(new ZipEntry("a.txt"));
            z.write(content.getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
    }

    @Test
    void aJarRewrittenOnDiskIsReadAgain() throws Exception {
        Path j = dir.resolve("lib-SNAPSHOT.jar");
        jar(j, "one");
        assertArrayEquals("one".getBytes(StandardCharsets.UTF_8), Zips.read(j, "a.txt"));
        Zips.closeIdle(Long.MAX_VALUE); // as after the idle time: the file is no longer held open (Windows)
        jar(j, "second version");
        Files.setLastModifiedTime(j, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertArrayEquals("second version".getBytes(StandardCharsets.UTF_8), Zips.read(j, "a.txt"));
        Zips.closeIdle(Long.MAX_VALUE);
        assertEquals(0, Zips.openCount());
        Files.delete(j); // must not fail: nothing holds the jar
    }
}
