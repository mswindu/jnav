package dev.jnav.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where paths and links lead. The links are a map: creating real ones needs a right that few Windows users have. */
@EnabledOnOs(OS.WINDOWS)
class NetworkPathsTest {
    private static final Path PROJECT = Path.of("C:\\work\\app");

    private static boolean foreign(String path) {
        return NetworkPaths.isForeign(Path.of(path), PROJECT);
    }

    @Test
    void sharesOfOtherComputersAreForeignInEveryForm() {
        for (String p : new String[] {"\\\\host\\share\\x", "//host/share/x", "\\\\?\\UNC\\host\\share\\x"}) assertTrue(foreign(p), p);
        for (String p : new String[] {"D:\\x", "x", "\\\\wsl$\\Ubuntu\\home", "\\\\wsl.localhost\\Ubuntu\\home"}) assertFalse(foreign(p), p);
        assertFalse(NetworkPaths.isForeign(Path.of("\\\\NAS\\work\\b"), Path.of("\\\\nas\\work\\a")), "the share the project is on");
        assertTrue(NetworkPaths.isForeign(Path.of("\\\\other\\work\\b"), Path.of("\\\\nas\\work\\a")));
    }

    private static boolean away(String path, Map<String, String> links) {
        return NetworkPaths.leadsAway(Path.of(path), PROJECT, p -> links.containsKey(p.toString()) ? Path.of(links.get(p.toString())) : null);
    }

    @Test
    void aLinkAnywhereInThePathCounts() {
        Map<String, String> links = Map.of("C:\\work\\app\\link", "\\\\host\\share", "C:\\work\\app\\local", "..\\lib");
        assertTrue(away("C:\\work\\app\\link\\settings.xml", links));
        assertTrue(away("C:\\work\\app\\link", links));
        assertFalse(away("C:\\work\\app\\local\\settings.xml", links));
        assertFalse(away("C:\\work\\app\\plain\\settings.xml", links));
    }

    @Test
    void linksAreFollowedThroughLinks() {
        assertTrue(away("C:\\work\\app\\a\\pom.xml", Map.of("C:\\work\\app\\a", "b\\c", "C:\\work\\app\\b", "\\\\host\\share")));
        assertTrue(away("C:\\work\\app\\a", Map.of("C:\\work\\app\\a", "b", "C:\\work\\app\\b", "a")), "a circle leads nowhere");
    }
}
