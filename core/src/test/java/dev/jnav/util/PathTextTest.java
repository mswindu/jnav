package dev.jnav.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PathTextTest {
    @TempDir
    Path dir;

    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");

    @Test
    void theRootIsReplacedAtPathBoundariesOnly() {
        Path root = dir.resolve("my app");
        String r = root.toString();
        String text = "a " + r + "/x b " + r + "\\y c \"" + r + "\" d " + r + "2/z e " + r;
        assertEquals("a <root>/x b <root>\\y c \"<root>\" d " + r + "2/z e <root>", PathText.replaceRoot(text, root, "<root>"));
    }

    @Test
    void theRootWrittenWithForwardSlashesIsReplacedToo() {
        Path root = dir.resolve("app");
        String slashes = root.toString().replace('\\', '/');
        assertEquals("-s <root>/s.xml", PathText.replaceRoot("-s " + slashes + "/s.xml", root, "<root>"));
    }

    @Test
    void caseDoesNotMatterOnWindowsOnly() {
        Path root = dir.resolve("App");
        String upper = root.toString().toUpperCase(Locale.ROOT) + "/x";
        assertEquals(WINDOWS ? "<root>/x" : upper, PathText.replaceRoot(upper, root, "<root>"));
    }

    @Test
    void aPathLeavingTheRootIsKept() {
        Path root = dir.resolve("app");
        String r = root.toString();
        assertEquals(r + "/../settings.xml", PathText.replaceRoot(r + "/../settings.xml", root, "<root>"));
        assertEquals("<root>/..x/s.xml", PathText.replaceRoot(r + "/..x/s.xml", root, "<root>"));
        assertEquals("<root>/sub/../s.xml", PathText.replaceRoot(r + "/sub/../s.xml", root, "<root>"));
    }

    @Test
    void textWithoutTheRootAndNullAreKept() {
        Path root = dir.resolve("app");
        assertEquals("nothing here", PathText.replaceRoot("nothing here", root, "<root>"));
        assertEquals(null, PathText.replaceRoot(null, root, "<root>"));
    }
}
