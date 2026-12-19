package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.JarContainer;
import dev.jnav.index.ZipsAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** "Did you mean": {@link Resolver#fuzzy}. */
class SimilarNamesTest {
    @TempDir
    Path dir;

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private Resolver resolver(String... classes) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        for (String c : classes) {
            int dot = c.lastIndexOf('.');
            files.put(c.replace('.', '/') + ".java", "package " + c.substring(0, dot) + "; public class " + c.substring(dot + 1) + " {}");
        }
        Path own = Files.createTempDirectory(dir, "jar");
        JarContainer jar = JarContainer.of(TestBuilds.jar(own, "names-1.0", files), "org.n:names:1.0", null);
        return new Resolver(ClassIndex.build(List.of(jar), Map.of()));
    }

    @Test
    void theClosestNameIsFirstThenTheShortest() throws IOException {
        Resolver rs = resolver("org.n.GadgetMapperFactory", "org.longer.GadgetMapper", "org.n.GadgetMapper", "org.n.Unrelated");
        assertEquals(List.of("org.n.GadgetMapper", "org.longer.GadgetMapper", "org.n.GadgetMapperFactory"), rs.fuzzy("GadgetMapper", 8));
        assertEquals(List.of("org.n.GadgetMapper", "org.longer.GadgetMapper"), rs.fuzzy("GadgetMaper", 8));
        assertEquals(List.of("org.n.GadgetMapper"), rs.fuzzy("GadgetMaper", 1));
    }

    @Test
    void internalAndShadedClassesAreNeverSuggested() throws IOException {
        Resolver rs = resolver("org.n.internal.GadgetMapper", "org.shaded.GadgetMapper", "org.n.api.GadgetMappers");
        assertEquals(List.of("org.n.api.GadgetMappers"), rs.fuzzy("GadgetMapper", 8));
        assertEquals(List.of(), resolver("org.n.internal.GadgetMapper").fuzzy("GadgetMaper", 8));
    }
}
