package dev.jnav.build;

import dev.jnav.util.Log;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java release each module of a Maven build compiles for, read from its POMs without running Maven: the
 * maven-compiler-plugin configuration and the {@code maven.compiler.*} properties, following parent
 * POMs on disk and in the local repository (e.g. spring-boot-starter-parent sets 17 by default).
 */
final class MavenTarget {
    private static final Set<String> SKIP = Set.of(".git", ".idea", ".mvn", "node_modules", "target", "build", "src", "out");
    private static final Pattern PROP = Pattern.compile("\\$\\{([^}]+)}");
    private static final int MAX_POMS = 300;

    /** @param packaging null: {@code jar} */
    private record Pom(String packaging, Map<String, String> props, Map<String, String> compiler) {}

    private final Map<Path, Pom> cache = new HashMap<>();
    private final Path localRepo;

    private MavenTarget(Path localRepo) {
        this.localRepo = localRepo;
    }

    /**
     * Adds to the modules what their POMs say of their code; parents are looked up in {@code localRepo}. A release that
     * Maven itself told stays: it knows which profiles are active.
     */
    static void read(List<Resolution.Module> modules, Path localRepo) {
        MavenTarget t = new MavenTarget(localRepo);
        for (Resolution.Module m : modules) {
            Pom pom = t.effective(m.pom, 0);
            if (pom == null) continue;
            // a parent or a list of versions, often with the Java of another decade
            m.empty = "pom".equals(pom.packaging);
            if (m.empty) m.javaRelease = null;
            else if (m.javaRelease == null) m.javaRelease = release(pom);
        }
    }

    /** Null if the POM and its parents do not say. */
    private static Integer release(Pom p) {
        for (String v : new String[] {
                p.compiler.get("release"), p.props.get("maven.compiler.release"),
                p.compiler.get("target"), p.props.get("maven.compiler.target"),
                p.compiler.get("source"), p.props.get("maven.compiler.source")}) {
            if (v == null) continue;
            int r = GradleResolver.parseRelease(interpolate(v, p.props));
            if (r > 0) return r;
        }
        return null;
    }

    /** Properties and compiler settings with the parent chain applied (child wins). */
    private Pom effective(Path pom, int depth) {
        if (depth > 12 || !Files.isRegularFile(pom)) return null;
        Path key = pom.toAbsolutePath().normalize();
        if (cache.containsKey(key)) return cache.get(key);
        cache.put(key, null); // cycle guard
        Pom result = null;
        try {
            Element project = parse(pom).getDocumentElement();
            Map<String, String> props = new HashMap<>();
            Map<String, String> compiler = new HashMap<>();
            Element parent = child(project, "parent");
            if (parent != null) {
                Pom pp = effective(parentPom(pom, parent), depth + 1);
                if (pp != null) {
                    props.putAll(pp.props);
                    compiler.putAll(pp.compiler);
                }
            }
            Element properties = child(project, "properties");
            if (properties != null) {
                for (Node n = properties.getFirstChild(); n != null; n = n.getNextSibling()) {
                    if (n instanceof Element e) props.put(e.getTagName(), e.getTextContent().trim());
                }
            }
            Element build = child(project, "build");
            if (build != null) {
                Element pm = child(build, "pluginManagement");
                compilerConfig(pm == null ? null : child(pm, "plugins"), compiler);
                compilerConfig(child(build, "plugins"), compiler);
            }
            result = new Pom(text(project, "packaging"), props, compiler);
        } catch (Exception e) {
            Log.warn("cannot read " + pom, e);
        }
        cache.put(key, result);
        return result;
    }

    private static void compilerConfig(Element plugins, Map<String, String> into) {
        if (plugins == null) return;
        for (Node n = plugins.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element plugin) || !"plugin".equals(plugin.getTagName())) continue;
            if (!"maven-compiler-plugin".equals(text(plugin, "artifactId"))) continue;
            Element conf = child(plugin, "configuration");
            if (conf == null) continue;
            for (String k : new String[] {"release", "target", "source"}) {
                String v = text(conf, k);
                if (v != null && !v.isEmpty()) into.put(k, v);
            }
        }
    }

    private Path parentPom(Path pom, Element parent) {
        String rel = text(parent, "relativePath");
        Path dir = pom.getParent();
        if (rel == null) rel = "../pom.xml";
        if (!rel.isEmpty() && dir != null) {
            Path p = dir.resolve(rel).normalize();
            if (Files.isDirectory(p)) p = p.resolve("pom.xml");
            if (Files.isRegularFile(p) && sameArtifact(p, text(parent, "artifactId"))) return p;
        }
        String g = text(parent, "groupId");
        String a = text(parent, "artifactId");
        String v = text(parent, "version");
        if (g == null || a == null || v == null || localRepo == null || v.contains("${")) return Path.of("");
        return localRepo.resolve(g.replace('.', '/')).resolve(a).resolve(v).resolve(a + "-" + v + ".pom");
    }

    private static boolean sameArtifact(Path pom, String artifactId) {
        try {
            return artifactId == null || artifactId.equals(text(parse(pom).getDocumentElement(), "artifactId"));
        } catch (Exception e) {
            return false;
        }
    }

    static String interpolate(String v, Map<String, String> props) {
        String s = v;
        for (int i = 0; i < 6 && s.contains("${"); i++) {
            Matcher m = PROP.matcher(s);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String r = props.get(m.group(1));
                m.appendReplacement(sb, Matcher.quoteReplacement(r != null ? r : m.group()));
            }
            m.appendTail(sb);
            if (sb.toString().equals(s)) break;
            s = sb.toString();
        }
        return s;
    }

    /** artifactIds of the build's modules, read from their POMs. */
    static Set<String> moduleArtifactIds(Path root) {
        Set<String> out = new LinkedHashSet<>();
        for (Path pom : modulePoms(root)) {
            try {
                String id = text(parse(pom).getDocumentElement(), "artifactId");
                if (id != null && !id.isEmpty()) out.add(id);
            } catch (Exception e) {
                Log.warn("cannot read " + pom, e);
            }
        }
        return out;
    }

    private static List<Path> modulePoms(Path root) {
        List<Path> out = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    if (!dir.equals(root) && (SKIP.contains(name) || name.startsWith("."))) return FileVisitResult.SKIP_SUBTREE;
                    Path pom = dir.resolve("pom.xml");
                    if (Files.isRegularFile(pom)) out.add(pom);
                    return out.size() >= MAX_POMS ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            Log.warn("cannot list modules of " + root, e);
        }
        return out;
    }

    static Document parse(Path f) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setExpandEntityReferences(false);
        DocumentBuilder builder = dbf.newDocumentBuilder();
        builder.setErrorHandler(new DefaultHandler()); // the default one prints to stderr; errors are thrown either way
        return builder.parse(f.toFile());
    }

    private static Element child(Element e, String name) {
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element c && name.equals(c.getTagName())) return c;
        }
        return null;
    }

    private static String text(Element e, String name) {
        Element c = child(e, name);
        return c == null ? null : c.getTextContent().trim();
    }
}
