package dev.jnav;

import dev.jnav.build.Artifact;
import dev.jnav.build.BuildInputs;
import dev.jnav.build.BuildRoot;
import dev.jnav.build.ClasspathCache;
import dev.jnav.build.ResolvedBuild;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    private TestBuilds() {}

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

    /** Like {@link #jar}, plus {@code dir/name-sources.jar} with the {@code .java} files, as Maven and Gradle place it. */
    public static Path jarWithSources(Path dir, String name, Map<String, String> files) throws IOException {
        Path jar = jar(dir, name, files);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(dir.resolve(name + "-sources.jar")))) {
            for (Map.Entry<String, String> e : files.entrySet()) {
                if (e.getKey().endsWith(".java")) put(out, e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        return jar;
    }

    /** A complete build in {@code dir} with these jars on its classpath; see {@link #build(Path, List, List, Integer, String)}. */
    public static BuildRoot build(Path dir, Artifact... artifacts) throws IOException {
        return build(dir, List.of(artifacts), List.of(), null, null);
    }

    /**
     * A build in {@code dir} whose dependency list is stored in the jnav cache as if Gradle or Maven had resolved it,
     * so a new {@code Workspace} serves it as READY without running a build tool. Maven if the test wrote a
     * {@code pom.xml}, else Gradle with an empty {@code settings.gradle} (its cache key depends only on the build files).
     */
    public static BuildRoot build(Path dir, List<Artifact> artifacts, List<String> failures, Integer javaRelease, String hint)
            throws IOException {
        Files.createDirectories(dir);
        BuildRoot root;
        if (Files.isRegularFile(dir.resolve("pom.xml"))) {
            root = new BuildRoot(dir, BuildRoot.Kind.MAVEN);
        } else {
            if (!Files.exists(dir.resolve("settings.gradle"))) Files.writeString(dir.resolve("settings.gradle"), "");
            root = new BuildRoot(dir, BuildRoot.Kind.GRADLE);
        }
        ClasspathCache.store(root, new ResolvedBuild(dir.toString(), BuildInputs.key(root), System.currentTimeMillis(),
                artifacts, failures, null, List.of(), javaRelease, hint));
        return root;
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
