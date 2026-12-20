package dev.jnav.workspace;

import dev.jnav.build.BuildRoot;
import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Classes of the project itself (its modules' {@code src/main/java}), by file name only.
 * jnav does not navigate project code, but it must not mistake it for a dependency: a module
 * installed in ~/.m2 may be older than its sources. Questions about project classes are answered
 * with the path of the source file.
 */
public final class ProjectClasses {
    private static final Set<String> SKIP = Set.of(".git", ".gradle", ".idea", "node_modules", "build", "target", "out", "bin");

    /** group:artifact of each build's own Maven modules, by build root. */
    private final Map<Path, Set<String>> moduleCoords = new HashMap<>();
    private final Map<String, Path> byName = new HashMap<>();
    private final Map<String, List<String>> bySimpleLower = new HashMap<>();

    public static ProjectClasses scan(List<BuildRoot> roots) {
        ProjectClasses pc = new ProjectClasses();
        for (BuildRoot r : roots) pc.scanRoot(r.dir());
        return pc;
    }

    private void scanRoot(Path root) {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    if (!dir.equals(root) && (SKIP.contains(name) || name.startsWith("."))) return FileVisitResult.SKIP_SUBTREE;
                    if (name.equals("src")) {
                        if (NetworkPaths.isDirectory(dir.resolve("main"))) addSources(dir.resolve("main").resolve("java"));
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path pom = dir.resolve("pom.xml");
                    if (NetworkPaths.isFile(pom)) addModule(root, pom);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            Log.warn("cannot scan project " + root, e);
        }
    }

    private void addSources(Path javaRoot) {
        if (!NetworkPaths.isDirectory(javaRoot)) return;
        try (var files = Files.walk(javaRoot)) {
            files.filter(f -> f.toString().endsWith(".java") && !f.getFileName().toString().equals("package-info.java")
                            && !f.getFileName().toString().equals("module-info.java"))
                    .forEach(f -> {
                        String rel = javaRoot.relativize(f).toString().replace('\\', '/');
                        String bin = rel.substring(0, rel.length() - 5).replace('/', '.');
                        if (byName.putIfAbsent(bin, f) == null) {
                            String simple = bin.substring(bin.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                            bySimpleLower.computeIfAbsent(simple, k -> new ArrayList<>()).add(bin);
                        }
                    });
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot list sources in " + javaRoot, e);
        }
    }

    private void addModule(Path root, Path pom) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setExpandEntityReferences(false);
            Document d = f.newDocumentBuilder().parse(pom.toFile());
            Element project = d.getDocumentElement();
            String artifactId = child(project, "artifactId");
            String groupId = child(project, "groupId");
            if (groupId == null) {
                Element parent = childElement(project, "parent");
                if (parent != null) groupId = child(parent, "groupId");
            }
            if (groupId != null && artifactId != null) {
                moduleCoords.computeIfAbsent(root, k -> new HashSet<>()).add(groupId + ":" + artifactId);
            }
        } catch (Exception e) {
            Log.warn("cannot read " + pom, e);
        }
    }

    private static Element childElement(Element e, String name) {
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element c && name.equals(c.getTagName())) return c;
        }
        return null;
    }

    private static String child(Element e, String name) {
        Element c = childElement(e, name);
        return c == null ? null : c.getTextContent().trim();
    }

    /**
     * True if {@code group:artifact:version} is one of the modules of the build at {@code root}. Only
     * that build: another build of the workspace may depend on a released version of it, which is a real jar.
     */
    public boolean isModule(Path root, String coords) {
        int last = coords.lastIndexOf(':');
        Set<String> own = moduleCoords.get(root);
        return last > 0 && own != null && own.contains(coords.substring(0, last));
    }

    /** Project classes matching a class name the same way dependency classes are matched. */
    public List<String> find(String q) {
        String name = q.replace('$', '.');
        if (byName.containsKey(name)) return List.of(name);
        List<String> out = new ArrayList<>();
        String last = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        for (String bin : bySimpleLower.getOrDefault(last, List.of())) {
            if (bin.equals(name) || bin.endsWith("." + name) || bin.equalsIgnoreCase(name) || bin.toLowerCase(Locale.ROOT).endsWith("." + name.toLowerCase(Locale.ROOT))) {
                out.add(bin);
            }
        }
        // nested class query "Outer.Inner": the file is the outer class
        if (out.isEmpty() && name.contains(".")) {
            String outer = name.substring(0, name.lastIndexOf('.'));
            String outerSimple = outer.substring(outer.lastIndexOf('.') + 1);
            if (!outerSimple.isEmpty() && Character.isUpperCase(outerSimple.charAt(0)) && !outer.contains("..")) {
                for (String bin : find(outer)) if (Character.isUpperCase(bin.charAt(bin.lastIndexOf('.') + 1))) out.add(bin);
            }
        }
        return out;
    }

    public Path file(String bin) {
        return byName.get(bin);
    }

    public int size() {
        return byName.size();
    }
}
