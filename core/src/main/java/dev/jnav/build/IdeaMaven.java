package dev.jnav.build;

import dev.jnav.util.Dirs;
import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Maven settings of the IntelliJ IDEA project that contains a build: the settings file, local
 * repository and Maven installation the user builds with (Settings | Build Tools | Maven). IDEA keeps
 * them in {@code .idea/workspace.xml}, component {@code MavenImportPreferences}, and stores only
 * values that differ from the defaults.
 */
final class IdeaMaven {
    /**
     * Values from one IDEA project; null (or empty) when not set there. {@code ideaDir} is the {@code .idea}
     * directory. {@code runnerEnv}, {@code runnerProperties} and {@code runnerVmOptions} are the Maven Runner
     * settings (Environment variables, Properties, VM options); {@code importerVmOptions} the importer's.
     */
    record Settings(Path ideaDir, String userSettingsFile, String localRepository, String homeType, String customHome,
                    Map<String, String> runnerEnv, Map<String, String> runnerProperties, String runnerVmOptions,
                    String importerVmOptions) {}

    private record Cached(FileTime mtime, long size, Settings settings) {}

    private static final Map<Path, Cached> CACHE = new ConcurrentHashMap<>();
    private static volatile List<Path> bundled;

    private IdeaMaven() {}

    /** Settings of the nearest IDEA project at or above the build directory, or null. */
    static Settings of(Path buildDir) {
        for (Path d = buildDir.toAbsolutePath().normalize(); d != null; d = d.getParent()) {
            Path idea = d.resolve(".idea");
            if (!NetworkPaths.isDirectory(idea)) continue;
            Path ws = idea.resolve("workspace.xml");
            return NetworkPaths.isFile(ws) ? read(ws) : null; // null: an IDEA project without Maven settings
        }
        return null;
    }

    static Settings read(Path workspaceXml) {
        try {
            FileTime mtime = Files.getLastModifiedTime(workspaceXml);
            long size = Files.size(workspaceXml);
            Cached c = CACHE.get(workspaceXml);
            if (c != null && c.mtime.equals(mtime) && c.size == size) return c.settings;
            Settings s = parse(workspaceXml);
            CACHE.put(workspaceXml, new Cached(mtime, size, s));
            return s;
        } catch (IOException e) {
            return null;
        }
    }

    private static Settings parse(Path workspaceXml) {
        Path ideaDir = workspaceXml.getParent();
        Path projectDir = ideaDir.getParent();
        try {
            Element root = MavenTarget.parse(workspaceXml).getDocumentElement();
            Element prefs = component(root, "MavenImportPreferences");
            Element runner = component(root, "MavenRunner");
            if (prefs == null && runner == null) return null;
            Map<String, String> general = options(first(prefs, "MavenGeneralSettings"));
            Map<String, String> importing = options(first(prefs, "MavenImportingSettings"));
            String type = general.get("mavenHomeTypeForPersistence");
            String custom = general.get("customMavenHome");
            String legacy = general.get("mavenHome"); // before 2023: a path, or e.g. "Bundled (Maven 3)"
            if (custom == null && legacy != null) {
                String l = legacy.toLowerCase();
                if (l.contains("bundled")) type = type != null ? type : (l.contains("4") ? "BUNDLED4" : "BUNDLED3");
                else if (l.contains("wrapper")) type = type != null ? type : "WRAPPER";
                else if (!legacy.isBlank()) {
                    custom = legacy;
                    if (type == null) type = "CUSTOM";
                }
            }
            Map<String, String> runnerOpts = runner == null ? Map.of() : options(runner);
            return new Settings(ideaDir,
                    expand(general.get("userSettingsFile"), projectDir),
                    expand(general.get("localRepository"), projectDir),
                    type, expand(custom, projectDir),
                    macros(map(runner, "environmentProperties"), projectDir),
                    macros(map(runner, "mavenProperties"), projectDir),
                    macros(runnerOpts.get("vmOptions"), projectDir),
                    macros(importing.get("vmOptionsForImporter"), projectDir));
        } catch (Exception e) {
            Log.warn("cannot read IntelliJ settings " + workspaceXml, e);
        }
        return null;
    }

    private static Element component(Element root, String name) {
        NodeList comps = root.getElementsByTagName("component");
        for (int i = 0; i < comps.getLength(); i++) {
            Element c = (Element) comps.item(i);
            if (name.equals(c.getAttribute("name"))) return c;
        }
        return null;
    }

    private static Element first(Element parent, String tag) {
        if (parent == null) return null;
        NodeList l = parent.getElementsByTagName(tag);
        return l.getLength() == 0 ? null : (Element) l.item(0);
    }

    /** Direct {@code <option name=".." value=".."/>} children. */
    private static Map<String, String> options(Element e) {
        Map<String, String> out = new HashMap<>();
        if (e == null) return out;
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element o && "option".equals(o.getTagName()) && o.hasAttribute("value")) {
                out.put(o.getAttribute("name"), o.getAttribute("value"));
            }
        }
        return out;
    }

    /** {@code <option name="x"><map><entry key=".." value=".."/></map></option>}, in file order. */
    private static Map<String, String> map(Element e, String option) {
        Map<String, String> out = new LinkedHashMap<>();
        if (e == null) return out;
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element o) || !"option".equals(o.getTagName()) || !option.equals(o.getAttribute("name"))) continue;
            NodeList entries = o.getElementsByTagName("entry");
            for (int i = 0; i < entries.getLength(); i++) {
                Element en = (Element) entries.item(i);
                if (!en.getAttribute("key").isEmpty()) out.put(en.getAttribute("key"), en.getAttribute("value"));
            }
        }
        return out;
    }

    /** Replaces the IDEA path macros we know and keeps everything else (values may contain '$'). */
    static String macros(String v, Path projectDir) {
        if (v == null || v.isBlank()) return null;
        return v.replace("$USER_HOME$", Dirs.home().toString())
                .replace("$PROJECT_DIR$", projectDir == null ? "$PROJECT_DIR$" : projectDir.toString());
    }

    private static Map<String, String> macros(Map<String, String> m, Path projectDir) {
        Map<String, String> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(k, v == null ? "" : macros(v, projectDir) == null ? v : macros(v, projectDir)));
        return out;
    }

    /** Expands IDEA path macros; null for empty values or macros we do not know. */
    static String expand(String v, Path projectDir) {
        if (v == null || v.isBlank()) return null;
        String s = v.trim()
                .replace("$USER_HOME$", Dirs.home().toString())
                .replace("$PROJECT_DIR$", projectDir == null ? "$PROJECT_DIR$" : projectDir.toString());
        return s.contains("$") ? null : s;
    }

    /**
     * Maven installations bundled with installed IntelliJ IDEA versions, newest first
     * ({@code plugins/maven/lib/maven3}). Used when there is no mvnw and no mvn on PATH.
     */
    static List<Path> bundledHomes() {
        List<Path> b = bundled;
        if (b != null) return b;
        List<Path> bases = new ArrayList<>();
        Path home = Dirs.home();
        if (Dirs.isWindows()) {
            for (String env : List.of("ProgramFiles", "ProgramFiles(x86)")) {
                String v = System.getenv(env);
                if (v != null) bases.add(Path.of(v, "JetBrains"));
            }
            String local = System.getenv("LOCALAPPDATA");
            Path la = local != null ? Path.of(local) : home.resolve("AppData").resolve("Local");
            bases.add(la.resolve("Programs"));
            bases.add(la.resolve("JetBrains").resolve("Toolbox").resolve("apps"));
        } else if (Dirs.isMac()) {
            bases.add(Path.of("/Applications"));
            bases.add(home.resolve("Applications"));
            bases.add(home.resolve("Library/Application Support/JetBrains/Toolbox/apps"));
        } else {
            bases.add(Path.of("/opt"));
            bases.add(Path.of("/snap"));
            bases.add(home.resolve(".local/share/JetBrains/Toolbox/apps"));
            bases.add(home.resolve("idea"));
        }
        List<Path> found = new ArrayList<>();
        for (Path base : bases) collect(base, 0, found);
        found.sort(Comparator.comparing(IdeaMaven::mtime).reversed());
        bundled = List.copyOf(found);
        return bundled;
    }

    private static void collect(Path dir, int depth, List<Path> out) {
        if (!Files.isDirectory(dir) || depth > 4) return;
        for (String sub : List.of("plugins/maven/lib/maven3", "Contents/plugins/maven/lib/maven3")) {
            Path m = dir.resolve(sub);
            if (Files.isRegularFile(m.resolve("bin").resolve(Dirs.isWindows() ? "mvn.cmd" : "mvn"))) {
                out.add(m);
                return;
            }
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, Files::isDirectory)) {
            for (Path child : ds) {
                String n = child.getFileName().toString().toLowerCase();
                // Only descend into what looks like an IDE install or a Toolbox channel/build directory.
                if (depth == 0 && !(n.contains("idea") || n.contains("intellij"))) continue;
                collect(child, depth + 1, out);
            }
        } catch (IOException | RuntimeException ignored) {
            // unreadable directory
        }
    }

    private static FileTime mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }
}
