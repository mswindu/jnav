package dev.jnav;

import dev.jnav.build.Artifact;
import dev.jnav.build.BuildInputs;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.ClasspathCache;
import dev.jnav.build.ResolvedBuild;
import dev.jnav.index.ZipsAccess;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

/** Builds with real dependency jars for tests, without running Gradle or Maven. */
public final class TestBuilds {
    /** Source of {@code org/lib/Greeter.java}, a small library class: a constant, two constructors, overloads, a nested class. */
    public static final String GREETER = """
            package org.lib;

            public class Greeter {
                public static final int LIMIT = 3;

                public Greeter() {
                }

                public Greeter(String name) {
                }

                public String hello(String name) {
                    return "hi " + name;
                }

                public String hello(String name, int times) {
                    return ("hi " + name).repeat(times);
                }

                public static class Inner {
                    public void run() {
                    }
                }
            }
            """;

    /** Coordinates of {@link #toolJar}. */
    public static final String TOOL = "org.x:x:1";

    private TestBuilds() {}

    /**
     * {@code dir/x-1.jar} (with sources): class {@code org.x.Tool} with method {@code run()}, resource
     * {@code META-INF/x.properties}. A jar of its own per test: jar containers are shared by the whole process.
     */
    public static Path toolJar(Path dir) throws IOException {
        return jarWithSources(Files.createDirectories(dir), "x-1", Map.of(
                "org/x/Tool.java", "package org.x; public class Tool { public void run() {} }",
                "META-INF/x.properties", "x=1\n"));
    }

    /**
     * Writes {@code dir/name.jar}. Files ending in {@code .java} are compiled with {@code --release 17}, so the class
     * files are the same on every JDK; other files are stored as they are (resources, or raw entries).
     */
    public static Path jar(Path dir, String name, Map<String, String> files) throws IOException {
        Path work = dir.resolve("javac-" + name);
        Path classes = Files.createDirectories(work.resolve("classes"));
        List<String> sources = new ArrayList<>();
        for (Map.Entry<String, String> e : files.entrySet()) {
            if (!e.getKey().endsWith(".java")) continue;
            Path f = work.resolve("src").resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue(), StandardCharsets.UTF_8);
            sources.add(f.toString());
        }
        if (!sources.isEmpty()) compile(classes, sources);

        Path jar = dir.resolve(name + ".jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar)); Stream<Path> compiled = Files.walk(classes)) {
            for (Path c : compiled.filter(Files::isRegularFile).sorted().toList()) {
                put(out, classes.relativize(c).toString().replace('\\', '/'), Files.readAllBytes(c));
            }
            for (Map.Entry<String, String> e : files.entrySet()) {
                if (!e.getKey().endsWith(".java")) put(out, e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        return jar;
    }

    /** A copy of the jar without one entry: a class compiled with a supertype that another jar has. */
    public static Path without(Path jar, String name, String entry) throws IOException {
        Path copy = Files.copy(jar, jar.resolveSibling(name + ".jar"));
        try (FileSystem zip = FileSystems.newFileSystem(copy)) {
            Files.delete(zip.getPath(entry));
        }
        return copy;
    }

    /** Like {@link #jar}, plus {@code dir/name-sources.jar} with the {@code .java} files, as Maven and Gradle place it. */
    public static Path jarWithSources(Path dir, String name, Map<String, String> files) throws IOException {
        Path jar = jar(dir, name, files);
        sourcesJar(dir, name, files);
        return jar;
    }

    /** Writes {@code dir/name-sources.jar}. Other sources than the jar was compiled from: what Lombok or a wrong upload leaves. */
    public static void sourcesJar(Path dir, String name, Map<String, String> files) throws IOException {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(dir.resolve(name + "-sources.jar")))) {
            for (Map.Entry<String, String> e : files.entrySet()) {
                if (e.getKey().endsWith(".java")) put(out, e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /**
     * Replaces {@code jar} (and its sources jar, if any) with one built from these files, as a user rebuilding a
     * SNAPSHOT does. Built elsewhere ({@link #jar} packs its whole work directory, old classes included), copied over
     * with a later modification time: a jar is re-read when its size or modification time changes, and some file
     * systems keep the time in whole seconds.
     */
    public static void replaceJar(Path jar, Map<String, String> files) throws IOException {
        String name = jar.getFileName().toString().replaceFirst("\\.jar$", "");
        Path fresh = jarWithSources(Files.createTempDirectory(jar.getParent(), "rebuilt-"), name, files);
        ZipsAccess.closeAll(); // Windows: an open jar cannot be replaced
        Files.copy(fresh, jar, StandardCopyOption.REPLACE_EXISTING);
        Path sources = jar.resolveSibling(name + "-sources.jar");
        if (Files.exists(sources)) {
            Files.copy(fresh.resolveSibling(name + "-sources.jar"), sources, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.setLastModifiedTime(jar, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
    }

    /** A jar on the compile classpath of main code (Gradle {@code compileClasspath}). */
    public static Artifact mainDep(String coords, Path jar) {
        return new Artifact(coords, jar.toString(), null, Artifact.MAIN_COMPILE, "compileClasspath");
    }

    /** A jar only on the test classpath (Gradle {@code testCompileClasspath}). */
    public static Artifact testDep(String coords, Path jar) {
        return new Artifact(coords, jar.toString(), null, Artifact.TEST_COMPILE, "testCompileClasspath");
    }

    /** A jar of main code that the build names by file, as in {@code files("libs/x.jar")}; it need not exist. */
    public static Artifact localJar(String path, Path jar) {
        return new Artifact(path, jar.toString(), null, Artifact.MAIN_COMPILE, "compileClasspath", true);
    }

    /**
     * A complete build in {@code dir} with these jars, stored in the jnav cache as if Gradle or Maven had resolved
     * it, so a new {@code Workspace} serves it as READY without running a build tool. Maven if the test wrote a
     * {@code pom.xml}, else Gradle with an otherwise empty {@code settings.gradle}. The build files carry the build's
     * path (see {@link #settingsGradle}), so builds of different tests never share a cache key.
     */
    public static BuildRoot build(Path dir, Artifact... artifacts) throws IOException {
        return store(dir, List.of(artifacts), List.of(), null, null);
    }

    /** A build whose list was made of the modules in these folders, relative to {@code dir}. */
    public static BuildRoot buildOf(Path dir, List<String> folders, List<String> includedBuilds, Artifact... artifacts) throws IOException {
        return buildOfModules(dir, folders.stream().map(f -> new ResolvedBuild.Module(f, null, false)).toList(), includedBuilds, artifacts);
    }

    public static BuildRoot buildOfModules(Path dir, List<ResolvedBuild.Module> modules, List<String> includedBuilds, Artifact... artifacts)
            throws IOException {
        BuildRoot root = build(dir, artifacts);
        ResolvedBuild b = ClasspathCache.load(BuildInputs.key(root), root);
        Integer lowest = modules.stream().map(ResolvedBuild.Module::javaRelease).filter(Objects::nonNull).min(Integer::compare).orElse(null);
        ClasspathCache.store(root, new ResolvedBuild(b.root(), b.key(), b.timestamp(), b.artifacts(), b.failures(), null, b.notes(), lowest, null,
                null, false, modules, includedBuilds));
        return root;
    }

    /** A jar on the compile classpath of these modules only (positions in the list of modules): the build has other versions of it. */
    public static Artifact usedBy(String coords, Path jar, Integer... modules) {
        return new Artifact(coords, jar.toString(), null, Artifact.MAIN_COMPILE, "compileClasspath", false, List.of(modules));
    }

    /** A build without jars whose resolution failed for some configurations or modules: its list is partial. */
    public static BuildRoot partialBuild(Path dir, String... failures) throws IOException {
        return store(dir, List.of(), List.of(failures), null, null);
    }

    /** A build without jars whose resolution left a hint for the user (e.g. which settings.xml to pass). */
    public static BuildRoot buildWithHint(Path dir, String hint) throws IOException {
        return store(dir, List.of(), List.of(), null, hint);
    }

    /** A build without jars that compiles for the given Java release. */
    public static BuildRoot buildForJava(Path dir, int javaRelease) throws IOException {
        return store(dir, List.of(), List.of(), javaRelease, null);
    }

    private static BuildRoot store(Path dir, List<Artifact> artifacts, List<String> failures, Integer javaRelease, String hint)
            throws IOException {
        Files.createDirectories(dir);
        BuildRoot root;
        if (Files.isRegularFile(dir.resolve("pom.xml"))) {
            Path pom = dir.resolve("pom.xml");
            String marker = "<!-- " + dir.toAbsolutePath() + " -->";
            if (!Files.readString(pom).contains(marker)) Files.writeString(pom, marker + "\n", StandardOpenOption.APPEND);
            root = new BuildRoot(dir, BuildRoot.Kind.MAVEN);
        } else {
            Path settings = dir.resolve("settings.gradle");
            // also when an older run left a settings.gradle without the marker in a fixed directory
            if (!Files.exists(settings) || !Files.readString(settings).contains("// " + dir.toAbsolutePath())) {
                settingsGradle(dir, Files.exists(settings) ? Files.readString(settings) : "");
            }
            root = new BuildRoot(dir, BuildRoot.Kind.GRADLE);
        }
        ClasspathCache.store(root, new ResolvedBuild(dir.toString(), BuildInputs.key(root), System.currentTimeMillis(),
                artifacts, failures, null, List.of(), javaRelease, hint));
        return root;
    }

    /**
     * Writes {@code settings.gradle} with this content and a comment naming the directory. The cache key of a build
     * depends only on its build files, not on its path, and the test cache is shared by the whole run (and kept
     * between runs): equal build files in two tests would share one cache entry.
     */
    public static Path settingsGradle(Path dir, String content) throws IOException {
        Files.createDirectories(dir);
        return Files.writeString(dir.resolve("settings.gradle"), content + "\n// " + dir.toAbsolutePath() + "\n");
    }

    /** Every file below {@code dir} with its content, to show that jnav changed nothing in a project. */
    public static Map<String, String> files(Path dir) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> all = Files.walk(dir)) {
            for (Path p : all.toList()) {
                String name = dir.relativize(p).toString().replace('\\', '/');
                out.put(name, Files.isDirectory(p) ? "(directory)" : new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1));
            }
        }
        return out;
    }

    private static void compile(Path classes, List<String> sources) {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        List<String> args = new ArrayList<>(List.of("--release", "17", "-proc:none", "-d", classes.toString()));
        args.addAll(sources);
        int rc = javac.run(null, log, log, args.toArray(String[]::new));
        if (rc != 0) throw new IllegalStateException("javac failed: " + log.toString(StandardCharsets.UTF_8));
    }

    private static void put(JarOutputStream out, String name, byte[] content) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(content);
        out.closeEntry();
    }
}
