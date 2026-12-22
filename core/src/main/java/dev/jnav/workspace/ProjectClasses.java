package dev.jnav.workspace;

import dev.jnav.build.BuildDiscovery;
import dev.jnav.build.BuildRoot;
import dev.jnav.util.Log;
import dev.jnav.util.NetworkPaths;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Classes of the project itself, by the names and folders of its source files only: main code, tests and other source sets,
 * and the code that the build generated. jnav does not navigate project code, but it must not mistake it for a dependency: a
 * module installed in ~/.m2 may be older than its sources, and a class that is "not on the classpath" is not a missing library
 * if it is the project's own. Questions about project classes are answered with the path of the source file.
 */
public final class ProjectClasses {
    private static final Set<String> SKIP = Set.of("node_modules", "out", "bin");
    /** Folders of what a build makes; the generated sources in them are the project's too. */
    private static final Set<String> OUTPUT = Set.of("build", "target");
    /** {@code src/main/java}, {@code src/commonMain/kotlin}, also {@code java21} and {@code scala-2.13}. */
    private static final Pattern LANGUAGE = Pattern.compile("(?:java|kotlin|scala|groovy)[\\d.-]*");
    private static final Pattern SOURCE_FILE = Pattern.compile("([^.]+)(?:\\.[^.]+)*\\.(java|kt|scala|groovy)");

    /**
     * @param name full name of the class as the folders give it; null in generated code, where nothing marks which folder
     *             the package begins with
     */
    public record SourceFile(String name, Path file) {
        /** In Java the file declares a class of its name. In Kotlin, Scala and Groovy it may hold others, or only functions. */
        public boolean isJava() {
            return file.toString().endsWith(".java");
        }
    }

    /** In the order in which an answer names the files. */
    private enum Kind {
        MAIN, OTHER_SOURCE_SET, TEST, GENERATED;

        /** @param sourceSet the folder in {@code src}: {@code main}, {@code commonMain}, {@code androidTest} */
        static Kind of(String sourceSet) {
            if (sourceSet.equals("main")) return MAIN;
            return sourceSet.toLowerCase(Locale.ROOT).contains("test") ? TEST : OTHER_SOURCE_SET;
        }
    }

    /** @param path the package, in generated code with the folders above it, and the name of the file: {@code com.app.Shop} */
    private record Entry(Kind kind, String path, Path file) {
        static final Comparator<Entry> ORDER = Comparator.comparing(Entry::kind).thenComparing(Entry::file);

        boolean inPackage(String pkg) {
            String own = path.substring(0, Math.max(0, path.lastIndexOf('.')));
            return kind == Kind.GENERATED ? ("." + own).endsWith("." + pkg) : own.equals(pkg);
        }

        SourceFile source() {
            return new SourceFile(kind == Kind.GENERATED ? null : path, file);
        }
    }

    /** group:artifact of each build's own Maven modules, by build root. */
    private final Map<Path, Set<String>> moduleCoords = new HashMap<>();
    private final Map<String, List<Entry>> bySimpleLower = new HashMap<>();
    private boolean classesInAnyFile;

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
                    // a module may have such a name too, as tools/build
                    boolean output = OUTPUT.contains(name) && !BuildDiscovery.hasBuildFiles(dir);
                    if (!dir.equals(root) && (output || SKIP.contains(name) || name.startsWith("."))) {
                        if (output) addGenerated(dir);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (name.equals("src")) {
                        addSourceSets(dir);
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

    /** Only the folders of a language: others may hold what is no code of the project, as {@code src/main/webapp/node_modules}. */
    private void addSourceSets(Path src) {
        for (Path set : folders(src)) {
            for (Path language : folders(set)) {
                if (!LANGUAGE.matcher(language.getFileName().toString()).matches()) continue;
                addFiles(language, Kind.of(set.getFileName().toString()));
            }
        }
    }

    /** {@code build/generated}, {@code build/generated-src}, {@code target/generated-sources}, {@code target/generated-test-sources}. */
    private void addGenerated(Path output) {
        for (Path dir : folders(output)) {
            if (dir.getFileName().toString().startsWith("generated")) addFiles(dir, Kind.GENERATED);
        }
    }

    private static List<Path> folders(Path dir) {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, NetworkPaths::isDirectory)) {
            ds.forEach(out::add);
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot list " + dir, e);
        }
        return out;
    }

    private void addFiles(Path root, Kind kind) {
        try (var files = Files.walk(root)) {
            files.forEach(f -> {
                var m = SOURCE_FILE.matcher(f.getFileName().toString());
                if (!m.matches() || m.group(1).equals("package-info") || m.group(1).equals("module-info")) return;
                Path folder = root.relativize(f).getParent();
                String path = (folder == null ? "" : folder.toString().replace('\\', '/').replace('/', '.') + ".") + m.group(1);
                bySimpleLower.computeIfAbsent(m.group(1).toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(new Entry(kind, path, f));
                if (!m.group(2).equals("java") && kind != Kind.TEST) classesInAnyFile = true;
            });
        } catch (IOException | RuntimeException e) {
            Log.warn("cannot list sources in " + root, e);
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

    /** Source files of the project class a name means, matched the same way dependency classes are; the main code first. */
    public List<SourceFile> find(String q) {
        String name = q.replace('$', '.');
        List<Entry> sameFileName = filesNamed(simpleName(name));
        List<Entry> found = sameFileName.stream().filter(e -> e.kind != Kind.GENERATED && e.path.equals(name)).toList();
        if (found.isEmpty()) {
            String end = "." + name.toLowerCase(Locale.ROOT);
            found = sameFileName.stream().filter(e -> ("." + e.path.toLowerCase(Locale.ROOT)).endsWith(end)).toList();
        }
        if (!found.isEmpty()) return sources(found);
        // the class with the functions of a Kotlin file: ApplicationKt is made of Application.kt
        if (name.endsWith("Kt")) {
            List<SourceFile> kotlin = find(name.substring(0, name.length() - 2)).stream().filter(s -> s.file().toString().endsWith(".kt")).toList();
            if (!kotlin.isEmpty()) return kotlin;
        }
        // nested class query "Outer.Inner": the file is the outer class
        if (!name.contains(".")) return List.of();
        String outer = name.substring(0, name.lastIndexOf('.'));
        if (!startsUpperCase(simpleName(outer)) || outer.contains("..")) return List.of();
        return find(outer).stream().filter(s -> startsUpperCase(s.file().getFileName().toString())).toList();
    }

    /**
     * Files with the simple name of this class, whatever their folders: in Kotlin the folders may leave out the part that
     * all packages begin with, and the package in the question may be a guess.
     */
    public List<SourceFile> findInAnyPackage(String name) {
        String simple = simpleName(name.replace('$', '.'));
        return startsUpperCase(simple) ? sources(filesNamed(simple)) : List.of(); // else the last part is a package or a method
    }

    /** A folder with source files of this very package, or null. */
    public Path folderOf(String pkg) {
        return bySimpleLower.values().stream().flatMap(List::stream).filter(e -> e.inPackage(pkg))
                .min(Entry.ORDER).map(e -> e.file.getParent()).orElse(null);
    }

    /** Whether the main code of the build at {@code root} has a file for this class, given by its full name. */
    public boolean isMainClass(Path root, String name) {
        return filesNamed(simpleName(name)).stream()
                .anyMatch(e -> e.kind == Kind.MAIN && e.path.equals(name) && e.file.startsWith(root));
    }

    /** Whether there is code in Kotlin, Scala or Groovy besides tests: any file may hold any class there. */
    public boolean classesInAnyFile() {
        return classesInAnyFile;
    }

    private List<Entry> filesNamed(String simpleName) {
        return bySimpleLower.getOrDefault(simpleName.toLowerCase(Locale.ROOT), List.of());
    }

    private static List<SourceFile> sources(List<Entry> entries) {
        return entries.stream().sorted(Entry.ORDER).map(Entry::source).toList();
    }

    private static String simpleName(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static boolean startsUpperCase(String s) {
        return !s.isEmpty() && Character.isUpperCase(s.charAt(0));
    }
}
