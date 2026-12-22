package dev.jnav.build;

import dev.jnav.config.MavenConfig;
import dev.jnav.util.Dirs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** jnav's Maven extension: what it writes, how jnav loads it, and the fallback to maven-dependency-plugin. */
class MavenProbeTest {
    /** An empty zip: a jar with no classes. */
    private static final byte[] EMPTY_ZIP = {'P', 'K', 5, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};

    @TempDir
    Path dir;

    @AfterEach
    void cleanConfig() throws IOException {
        Files.deleteIfExists(MavenConfig.file());
    }

    private Path jar(String name) throws IOException {
        Path p = dir.resolve(name);
        Files.createDirectories(p.getParent());
        return Files.write(p, new byte[0]);
    }

    // ---- output of the extension -------------------------------------------------------------------------

    @Test
    void theModulesThatWereResolvedAreKept() {
        Resolution res = new Resolution();
        MavenProbe.parse(List.of("probe\t1", "module\t" + dir + "\t" + dir.resolve("pom.xml") + "\t",
                "module\t" + dir.resolve("core") + "\t" + dir.resolve("core/pom-core.xml") + "\t1.8", "end"), res, new ArrayList<>());
        assertEquals(List.of("", "core"), res.folders(dir));
        assertEquals(dir.resolve("core/pom-core.xml"), res.modules.get(1).pom);
        assertNull(res.modules.get(0).javaRelease);
        assertEquals(8, res.modules.get(1).javaRelease);
    }

    @Test
    void dependenciesGetTheirScopeAndTheirSources() throws IOException {
        Path lib = jar("repo with space/lib-1.jar");
        Path test = jar("repo/junit-5.jar");
        Path rt = jar("repo/rt-2.jar");
        Path src = jar("repo/lib-1-sources.jar");
        Resolution res = new Resolution();
        List<String> failures = new ArrayList<>();
        MavenProbe.Output out = MavenProbe.parse(List.of(
                "probe\t1",
                "dep\tg\tlib\t\t1\tcompile\t" + lib,
                "dep\tg\tjunit\t\t5\ttest\t" + test,
                "dep\tg\trt\t\t2\truntime\t" + rt,
                "sources\tg\tlib\t1\t" + src,
                "end"), res, failures);
        assertEquals(MavenProbe.State.DONE, out.state());
        assertEquals(List.of(), failures);
        List<Artifact> as = res.artifacts();
        assertEquals(3, as.size(), as.toString());
        Artifact first = as.get(0);
        assertEquals("g:lib:1", first.coords());
        assertEquals(Artifact.MAIN_COMPILE, first.rank());
        assertEquals(src.toAbsolutePath().normalize().toString(), first.sources());
        assertTrue(as.stream().anyMatch(a -> a.coords().equals("g:rt:2") && a.rank() == Artifact.MAIN_RUNTIME), as.toString());
        assertTrue(as.stream().anyMatch(a -> a.coords().equals("g:junit:5") && a.rank() == Artifact.TEST_COMPILE), as.toString());
    }

    @Test
    void sourcesAndJavadocDeclaredAsDependenciesAreNotClasses() throws IOException {
        Path lib = jar("lib-1.jar");
        Path src = jar("lib-1-sources.jar");
        Path doc = jar("lib-1-javadoc.jar");
        Resolution res = new Resolution();
        MavenProbe.parse(List.of("probe\t1",
                "dep\tg\tlib\t\t1\tcompile\t" + lib,
                "dep\tg\tlib\tsources\t1\tcompile\t" + src,
                "dep\tg\tlib\tjavadoc\t1\tcompile\t" + doc,
                "end"), res, new ArrayList<>());
        List<Artifact> as = res.artifacts();
        assertEquals(1, as.size(), as.toString());
        assertEquals(src.toAbsolutePath().normalize().toString(), as.get(0).sources());
    }

    @Test
    void resolutionErrorsNameTheModuleAndHideCredentials() {
        List<String> failures = new ArrayList<>();
        MavenProbe.Output out = MavenProbe.parse(List.of("probe\t1",
                "error\tapp\tCould not resolve dependencies for project g:app:jar:1: Could not transfer artifact x:y:jar:1 from/to "
                        + "corp (https://bob:s3cret@repo.example/maven2): 401 Unauthorized",
                "end"), new Resolution(), failures);
        assertEquals(MavenProbe.State.DONE, out.state());
        assertEquals(1, failures.size(), failures.toString());
        String f = failures.get(0);
        assertTrue(f.startsWith("module app: Could not resolve dependencies"), f);
        assertFalse(f.contains("s3cret") || f.contains("bob"), f);
        assertTrue(f.contains("https://***@repo.example"), f);
    }

    @Test
    void whatTheFileSaysAboutHowFarMavenGot() {
        List<String> failures = new ArrayList<>();
        assertEquals(MavenProbe.State.NOT_LOADED, MavenProbe.parse(List.of(), new Resolution(), failures).state());
        assertEquals(MavenProbe.State.NOT_LOADED, MavenProbe.parse(List.of("something else"), new Resolution(), failures).state());
        assertEquals(MavenProbe.State.PROJECTS_UNREAD, MavenProbe.parse(List.of("probe\t1"), new Resolution(), failures).state());
        MavenProbe.Output crash = MavenProbe.parse(List.of("probe\t1", "crash\tjava.lang.NoSuchMethodError: x"), new Resolution(), failures);
        assertEquals(MavenProbe.State.CRASHED, crash.state());
        assertEquals("java.lang.NoSuchMethodError: x", crash.crash());
        crash = MavenProbe.parse(List.of("probe\t1", "crash\tno answer from http://bob:S3cretPw@h/x"), new Resolution(), failures);
        assertEquals("no answer from http://***@h/x", crash.crash());
    }

    @Test
    void aMissingFileMeansTheExtensionDidNotLoad() throws IOException {
        assertEquals(MavenProbe.State.NOT_LOADED, MavenProbe.parse(dir.resolve("none.tsv"), new Resolution(), new ArrayList<>()).state());
    }

    // ---- loading it into Maven ---------------------------------------------------------------------------

    @Test
    void theExtensionIsLoadedAndAskedToWriteItsFile() {
        Path jar = Path.of("ext.jar");
        Path out = Path.of("out.tsv");
        List<String> args = MavenProbe.args(jar, out, List.of("-s", "settings.xml"), List.of("-Xmx1g"));
        assertEquals(List.of("-Dmaven.ext.class.path=" + jar, "-Djnav.probe.out=" + out, "validate"), args);
    }

    @Test
    void extensionsTheBuildAlreadyLoadsAreKept() {
        Path jar = Path.of("ext.jar");
        Path out = Path.of("out.tsv");
        assertEquals("-Dmaven.ext.class.path=a.jar" + File.pathSeparator + jar,
                MavenProbe.args(jar, out, List.of("-Dmaven.ext.class.path=a.jar"), List.of()).get(0));
        assertEquals("-Dmaven.ext.class.path=b.jar" + File.pathSeparator + jar,
                MavenProbe.args(jar, out, List.of("-D", "maven.ext.class.path=b.jar"), List.of()).get(0));
        // from jvm.config or MAVEN_OPTS, which Maven reads only when its arguments have none
        assertEquals("-Dmaven.ext.class.path=c.jar" + File.pathSeparator + jar,
                MavenProbe.args(jar, out, List.of(), List.of("-Xmx1g", "-Dmaven.ext.class.path=c.jar")).get(0));
        assertEquals("-Dmaven.ext.class.path=a.jar" + File.pathSeparator + jar,
                MavenProbe.args(jar, out, List.of("-Dmaven.ext.class.path=a.jar"), List.of("-Dmaven.ext.class.path=c.jar")).get(0));
    }

    @Test
    void theExtensionJarRunsOnJava8AndIsWrittenOnce() throws IOException {
        Path cache = dir.resolve("cache");
        Path jar = MavenProbe.jar(cache);
        try (JarFile jf = new JarFile(jar.toFile())) {
            JarEntry components = jf.getJarEntry("META-INF/plexus/components.xml");
            assertNotNull(components, "components.xml");
            String xml = new String(jf.getInputStream(components).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(xml.contains("dev.jnav.mavenext.DependencyProbe"), xml);
            List<JarEntry> classes = jf.stream().filter(e -> e.getName().endsWith(".class")).toList();
            assertFalse(classes.isEmpty());
            for (JarEntry e : classes) {
                try (InputStream in = jf.getInputStream(e)) {
                    DataInputStream d = new DataInputStream(in);
                    assertEquals(0xCAFEBABE, d.readInt());
                    d.readUnsignedShort();
                    int major = d.readUnsignedShort();
                    assertTrue(major <= 52, e.getName() + " is class version " + major + ", Maven may run on Java 8");
                }
            }
        }
        FileTime written = Files.getLastModifiedTime(jar);
        Files.setLastModifiedTime(jar, FileTime.fromMillis(written.toMillis() - 60_000));
        FileTime older = Files.getLastModifiedTime(jar);
        assertEquals(jar, MavenProbe.jar(cache));
        assertEquals(older, Files.getLastModifiedTime(jar), "rewritten while a Maven may have it open");
    }

    // ---- fallback to maven-dependency-plugin ----------------------------------------------------------

    /** What a fake Maven writes as the extension's file: nothing (null), or these lines. */
    private record Run(ResolvedBuild result, List<String> calls) {}

    private Run resolveWithFake(String probeFile, String error) throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Files.writeString(root.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId>"
                + "<artifactId>app</artifactId><version>1</version></project>");
        Path work = Files.createDirectories(dir.resolve("work"));
        Path lib = jar("y-1.jar");
        Path deps = Files.writeString(dir.resolve("deps-ready.txt"),
                "The following files have been resolved:\n   x:y:jar:1:compile:" + lib + "\n");
        Path probe = probeFile == null ? null : Files.writeString(dir.resolve("probe-ready.tsv"), probeFile);
        Path log = dir.resolve("calls.log");
        Path bin = Files.createDirectories(dir.resolve("maven/bin"));
        // The probe's file and the plugin's list go to fixed names in the work directory.
        Path probeOut = work.resolve("probe.tsv");
        Path listOut = work.resolve("deps.txt");
        if (Dirs.isWindows()) {
            List<String> lines = new ArrayList<>(List.of("@echo off", ">>\"" + log + "\" echo %*"));
            if (probe != null) lines.add("copy /Y \"" + probe + "\" \"" + probeOut + "\" >nul");
            lines.add("copy /Y \"" + deps + "\" \"" + listOut + "\" >nul");
            if (error != null) {
                lines.add("echo " + error);
                lines.add("exit /b 1");
            }
            lines.add("exit /b 0");
            Files.writeString(bin.resolve("mvn.cmd"), String.join("\r\n", lines) + "\r\n");
        } else {
            List<String> lines = new ArrayList<>(List.of("#!/bin/sh", "echo \"$*\" >> '" + log + "'"));
            if (probe != null) lines.add("cp '" + probe + "' '" + probeOut + "'");
            lines.add("cp '" + deps + "' '" + listOut + "'");
            if (error != null) {
                lines.add("echo '" + error + "'");
                lines.add("exit 1");
            }
            lines.add("exit 0");
            Files.writeString(bin.resolve("mvn"), String.join("\n", lines) + "\n");
        }
        MavenConfig.update(root, new MavenConfig.Entry(null, null, null, bin.getParent().toString(), "3.8.1", null, null));
        ResolvedBuild r = MavenResolver.resolve(new BuildRoot(root, BuildRoot.Kind.MAVEN), "test-key", work);
        List<String> calls = Files.isRegularFile(log) ? Files.readAllLines(log, StandardCharsets.UTF_8) : List.of();
        return new Run(r, calls.stream().filter(l -> !l.isBlank()).toList());
    }

    @Test
    void theExtensionAnswersAlone() throws IOException {
        Path lib = jar("probe/z-2.jar");
        Run run = resolveWithFake("probe\t1\ndep\tx\tz\t\t2\tcompile\t" + lib + "\nend\n", null);
        assertEquals(1, run.calls().size(), run.calls().toString());
        assertTrue(run.calls().get(0).contains("-Djnav.probe.out="), run.calls().get(0));
        assertFalse(run.calls().get(0).contains("maven-dependency-plugin"), run.calls().get(0));
        assertEquals(List.of("x:z:2"), run.result().artifacts().stream().map(Artifact::coords).toList());
        assertTrue(run.result().notes().stream().anyMatch(n -> n.contains("no plugin ran")), run.result().notes().toString());
        assertFalse(run.result().notes().stream().anyMatch(n -> n.contains("maven-dependency-plugin")), run.result().notes().toString());
    }

    @Test
    void whenTheExtensionDoesNotLoadThePluginIsUsed() throws IOException {
        Run run = resolveWithFake(null, null);
        assertEquals(2, run.calls().size(), run.calls().toString());
        assertTrue(run.calls().get(1).contains("maven-dependency-plugin"), run.calls().get(1));
        assertEquals(List.of("x:y:1"), run.result().artifacts().stream().map(Artifact::coords).toList());
        assertTrue(run.result().notes().stream().anyMatch(n -> n.contains("maven-dependency-plugin")), run.result().notes().toString());
    }

    @Test
    void whenTheExtensionFailsInsideMavenThePluginIsUsed() throws IOException {
        Run run = resolveWithFake("probe\t1\ncrash\tjava.lang.NoSuchMethodError: something\n", null);
        assertEquals(2, run.calls().size(), run.calls().toString());
        assertEquals(List.of("x:y:1"), run.result().artifacts().stream().map(Artifact::coords).toList());
        assertTrue(run.result().notes().stream().anyMatch(n -> n.contains("NoSuchMethodError")), run.result().notes().toString());
    }

    @Test
    void anUnfinishedAnswerFromAMavenThatSucceededIsNotTrusted() throws IOException {
        // e.g. the disk was full when the extension wrote its list: "no jars" would read as "nothing on the classpath"
        Run run = resolveWithFake("probe\t1\n", null);
        assertEquals(2, run.calls().size(), run.calls().toString());
        assertEquals(List.of("x:y:1"), run.result().artifacts().stream().map(Artifact::coords).toList());
        assertTrue(run.result().notes().stream().anyMatch(n -> n.contains("unfinished")), run.result().notes().toString());
    }

    @Test
    void whenMavenFailsBeforeLoadingTheExtensionTheNoteSaysSo() throws IOException {
        Run run = resolveWithFake(null, "[ERROR] Error executing Maven: settings.xml is not well-formed");
        assertEquals(2, run.calls().size(), run.calls().toString());
        assertTrue(run.result().notes().stream().anyMatch(n -> n.contains("exited with code 1 before loading it")),
                run.result().notes().toString());
    }

    @Test
    void whenMavenCannotReadTheProjectsThePluginIsNotTriedInVain() throws IOException {
        Run run = resolveWithFake("probe\t1\n", "[ERROR] Non-resolvable parent POM for g:app:1: Could not find artifact g:parent:pom:1");
        assertEquals(1, run.calls().size(), run.calls().toString());
        assertTrue(run.result().artifacts().isEmpty(), run.result().toString());
        assertNotNull(run.result().error(), run.result().toString());
        assertTrue(run.result().error().contains("Non-resolvable parent POM"), run.result().error());
    }

    // ---- a real Maven ----------------------------------------------------------------------------------

    private static String sha1(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path write(Path f, String text) throws IOException {
        Files.createDirectories(f.getParent());
        return Files.writeString(f, text);
    }

    private static String pom(String artifactId, String packaging, String body) {
        return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>"
                + "<groupId>t</groupId><artifactId>" + artifactId + "</artifactId><version>1.0-SNAPSHOT</version>"
                + "<packaging>" + packaging + "</packaging>" + body + "</project>";
    }

    /**
     * A build whose module {@code app} depends on its sibling {@code core}, never installed, which depends on a library
     * in a file repository (and, with {@code missing}, on one that exists nowhere); {@code app} also has a plugin bound
     * to {@code validate} that exists nowhere. Runs the real Maven found on this machine (skipped without one), or the
     * one in {@code -Djnav.test.mavenHome}, against an empty local repository, with every repository mirrored to the
     * file one: no network.
     */
    private ResolvedBuild resolveRealBuild(boolean missing) throws IOException {
        Path root = dir.resolve("build");
        Path repo = dir.resolve("file-repo");
        write(repo.resolve("x/lib/1/lib-1.pom"), "<project><modelVersion>4.0.0</modelVersion><groupId>x</groupId>"
                + "<artifactId>lib</artifactId><version>1</version></project>");
        Files.write(repo.resolve("x/lib/1/lib-1.jar"), EMPTY_ZIP);
        Files.write(repo.resolve("x/lib/1/lib-1-sources.jar"), EMPTY_ZIP);
        // Maven 4 refuses artifacts without checksums
        try (Stream<Path> files = Files.list(repo.resolve("x/lib/1"))) {
            for (Path f : files.toList()) Files.writeString(f.resolveSibling(f.getFileName() + ".sha1"), sha1(Files.readAllBytes(f)));
        }
        String lib = "<dependency><groupId>x</groupId><artifactId>lib</artifactId><version>1</version></dependency>";
        String none = missing ? "<dependency><groupId>x</groupId><artifactId>gone</artifactId><version>1</version></dependency>" : "";
        // a profile that this JDK activates decides: only Maven itself knows that
        write(root.resolve("pom.xml"), pom("parent", "pom", "<properties><maven.compiler.release>17</maven.compiler.release></properties>"
                + "<modules><module>core</module><module>app</module></modules>"
                + "<profiles><profile><id>jdk9</id><activation><jdk>[9,)</jdk></activation><build><plugins><plugin>"
                + "<artifactId>maven-compiler-plugin</artifactId><configuration><release>11</release></configuration>"
                + "</plugin></plugins></build></profile></profiles>"));
        write(root.resolve("core/pom.xml"), pom("core", "jar", "<parent><groupId>t</groupId><artifactId>parent</artifactId>"
                + "<version>1.0-SNAPSHOT</version></parent><dependencies>" + lib + none + "</dependencies>"));
        write(root.resolve("app/pom.xml"), pom("app", "jar", "<parent><groupId>t</groupId><artifactId>parent</artifactId>"
                + "<version>1.0-SNAPSHOT</version></parent>"
                + "<dependencies><dependency><groupId>t</groupId><artifactId>core</artifactId><version>1.0-SNAPSHOT</version></dependency></dependencies>"
                + "<build><plugins><plugin><groupId>nowhere</groupId><artifactId>missing-maven-plugin</artifactId><version>1</version>"
                + "<executions><execution><phase>validate</phase><goals><goal>fail</goal></goals></execution></executions>"
                + "</plugin></plugins></build>"));
        Path settings = write(dir.resolve("settings.xml"), "<settings><mirrors><mirror><id>files</id><mirrorOf>*</mirrorOf><url>"
                + repo.toUri() + "</url></mirror></mirrors></settings>");
        String home = System.getProperty("jnav.test.mavenHome");
        boolean chosen = home != null && !home.isBlank();
        MavenConfig.update(root, new MavenConfig.Entry(settings.toString(), settings.toString(), dir.resolve("m2").toString(),
                chosen ? home : null, null, null, null));
        MavenSetup setup = MavenSetup.detect(root);
        if (chosen) assertFalse(setup.launchers().isEmpty(), "no Maven in " + home);
        else assumeTrue(!setup.launchers().isEmpty(), "no Maven on this machine");

        ResolvedBuild r = MavenResolver.resolve(new BuildRoot(root, BuildRoot.Kind.MAVEN), "test-key", dir.resolve("work"));

        assertTrue(r.notes().stream().anyMatch(n -> n.contains("no plugin ran")), r.notes() + " " + r.error() + " " + r.failures());
        assertFalse(r.notes().stream().anyMatch(n -> n.contains("maven-dependency-plugin")), r.notes().toString());
        if (chosen) {
            String name = Path.of(home).getFileName().toString();
            assertTrue(r.notes().stream().anyMatch(n -> n.contains(name)), "not run with " + home + ": " + r.notes());
        }
        try (Stream<Path> s = Files.walk(root)) {
            // Maven 4 itself keeps the reactor's POMs in project-local-repo and makes empty target/ folders, whatever it
            // runs (see docs/how-it-works.md); no other file may appear, so nothing was compiled or packaged
            List<Path> made = s.filter(p -> !p.getFileName().toString().equals("pom.xml") && Files.isRegularFile(p))
                    .filter(p -> !p.toString().contains("project-local-repo")).toList();
            assertEquals(List.of(), made, "files written into the project");
        }
        return r;
    }

    @Test
    void aRealMavenResolvesSiblingsWithoutBuildingThemAndRunsNoPlugin() throws IOException {
        ResolvedBuild r = resolveRealBuild(false);
        assertEquals(List.of("x:lib:1"), r.artifacts().stream().map(Artifact::coords).toList(), r.toString());
        assertNotNull(r.artifacts().get(0).sources(), r.toString());
        assertEquals(List.of(new ResolvedBuild.Module("", null, true), new ResolvedBuild.Module("core", 11, false),
                new ResolvedBuild.Module("app", 11, false)), r.modules());
        assertEquals(List.of(1, 2), r.artifacts().get(0).modules());
        assertEquals(List.of(), r.failures());
        assertEquals(null, r.error());
    }

    /** Maven must fail (so a settings.xml jnav chose is given up), and what did resolve is kept. */
    @Test
    void aRealMavenReportsWhatItCouldNotResolveAndKeepsTheRest() throws IOException {
        ResolvedBuild r = resolveRealBuild(true);
        assertEquals(List.of("x:lib:1"), r.artifacts().stream().map(Artifact::coords).toList(), r.toString());
        assertTrue(r.failures().stream().anyMatch(f -> f.startsWith("module core: ") && f.contains("x:gone")), r.failures().toString());
        assertNotNull(r.hint(), r.toString());
    }

    /** {@code <scope>system</scope>}: the jar is named by file and is on the compile classpath. */
    @Test
    void aSystemDependencyIsOnTheCompileClasspath() throws IOException {
        Path lib = jar("app/libs/secret.jar");
        Resolution res = new Resolution();
        MavenProbe.parse(List.of("probe\t1", "dep\tcorp\tsecret\t\t1\tsystem\t" + lib, "end"), res, new ArrayList<>());
        assertEquals(List.of(new Artifact("corp:secret:1", lib.toAbsolutePath().normalize().toString(), null,
                Artifact.MAIN_COMPILE, "system")), res.artifacts());
    }
}
