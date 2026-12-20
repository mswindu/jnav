package dev.jnav.build;

import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A Maven settings file that lies in a project without being used by it ({@code settings.xml} next to the POM, which
 * developers pass with {@code mvn -s}).
 */
final class OwnSettings {
    private static final List<String> DIRS = List.of("", ".mvn", ".m2");

    private OwnSettings() {}

    /** {@code settings.xml}, else the only other {@code *settings*.xml} of Maven; null if there is none or a choice. */
    static Path find(Path root) {
        List<Path> others = new ArrayList<>();
        for (String d : DIRS) {
            Path in = d.isEmpty() ? root : root.resolve(d);
            if (!NetworkPaths.isDirectory(in)) continue;
            if (isMavenSettings(in.resolve("settings.xml"))) return in.resolve("settings.xml");
            try (DirectoryStream<Path> files = Files.newDirectoryStream(in, "*.xml")) {
                for (Path f : files) {
                    if (f.getFileName().toString().toLowerCase(Locale.ROOT).contains("settings") && isMavenSettings(f)) others.add(f);
                }
            } catch (IOException | RuntimeException e) {
                Log.warn("cannot look for settings in " + in, e);
            }
        }
        return others.size() == 1 ? others.get(0) : null;
    }

    private static boolean isMavenSettings(Path f) {
        if (!NetworkPaths.isFile(f)) return false;
        try {
            return "settings".equals(MavenTarget.parse(f).getDocumentElement().getTagName());
        } catch (Exception e) {
            return false; // not XML: Maven could not read it either
        }
    }
}
