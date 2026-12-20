package dev.jnav.build;

import dev.jnav.util.Proc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reading the files the init script writes (one {@code .tsv} per Gradle project). */
class GradleResolverTest {
    @TempDir
    Path dir;

    private Path file(String name) throws IOException {
        return Files.write(dir.resolve(name), new byte[0]);
    }

    private static String line(String... fields) {
        return String.join("\t", fields) + "\n";
    }

    @Test
    void jarsGetTheRankOfTheirBestConfigurationAndTheirSources() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        String core = file("core-1.jar").toString();
        String coreSources = file("core-1-sources.jar").toString();
        String junit = file("junit-5.jar").toString();
        String agent = file("agent-2.jar").toString();
        String extra = file("extra-3.jar").toString();
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", dir.toString())
                + line("RELEASE", "17")
                + line("CONF", "testCompileClasspath")
                + line("ART", "org.junit:junit:5", junit)
                + line("ART", "org.core:core:1", core)
                + line("CONF", "compileClasspath")
                + line("ART", "org.core:core:1", core)
                + line("CONF", "runtimeClasspath")
                + line("ART", "org.agent:agent:2", agent)
                + line("SRC", "org.core:core:1", coreSources));
        Files.writeString(out.resolve("_lib.tsv"), line("PROJECT", ":lib", dir.toString())
                + line("RELEASE", "1.8")
                + line("CONF", "integrationTestCompileClasspath")
                + line("ART", "org.extra:extra:3", extra));

        Resolution res = new Resolution();
        assertEquals(2, GradleResolver.parseOutput(out, res));

        assertEquals(List.of(
                new Artifact("org.core:core:1", core, coreSources, Artifact.MAIN_COMPILE, "compileClasspath"),
                new Artifact("org.agent:agent:2", agent, null, Artifact.MAIN_RUNTIME, "runtimeClasspath"),
                new Artifact("org.junit:junit:5", junit, null, Artifact.TEST_COMPILE, "testCompileClasspath"),
                new Artifact("org.extra:extra:3", extra, null, Artifact.OTHER_COMPILE, "integrationTestCompileClasspath")),
                res.artifacts());
        assertEquals(8, res.javaRelease);
        assertEquals(List.of(), res.failures);
    }

    @Test
    void filesThatAreNotExistingJarsAreSkipped() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", dir.toString())
                + line("CONF", "compileClasspath")
                + line("ART", "org.bom:bom:1", file("bom-1.pom").toString())
                + line("ART", "org.gone:gone:1", dir.resolve("gone-1.jar").toString())
                + line("ART", "org.dir:dir:1", Files.createDirectories(dir.resolve("classes.jar")).toString()));

        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res);
        assertEquals(List.of(), res.artifacts());
    }

    /** A wrapper script of the project that fails as Gradle's does when services.gradle.org cannot be reached. */
    @Test
    void aFailedWrapperDownloadGivesTheHint() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        String error = "Exception in thread main java.net.UnknownHostException: services.gradle.org";
        Files.writeString(root.resolve("gradlew"), "#!/bin/sh\necho '" + error + "'\nexit 1\n");
        Files.writeString(root.resolve("gradlew.bat"), "@echo off\r\necho " + error + "\r\nexit /b 1\r\n");
        ResolvedBuild b = GradleResolver.resolve(new BuildRoot(root, BuildRoot.Kind.GRADLE), "key", dir.resolve("work"));
        assertFalse(b.usable());
        assertTrue(b.hint() != null && b.hint().contains("wrapper could not download Gradle"), String.valueOf(b.hint()));
    }

    @Test
    void theReasonIsTheExceptionOfTheWrapperNotItsStackTrace() {
        String reason = GradleResolver.gradleError(new Proc.Result(1, false, "Downloading https://h/gradle.zip\n\n"
                + "Exception in thread \"main\" java.net.ConnectException: Connection refused\n"
                + "\tat a.B.c(B.java:1)\n".repeat(9)));
        assertEquals("Exception in thread \"main\" java.net.ConnectException: Connection refused", reason);
    }

    @Test
    void failuresNameTheProjectAndConfiguration() throws IOException {
        Path out = Files.createDirectories(dir.resolve("out"));
        Files.writeString(out.resolve("_app.tsv"), line("PROJECT", ":app", dir.toString())
                + line("CONF", "compileClasspath")
                + line("FAIL", "compileClasspath", "Could not resolve org.x:y:1.")
                + line("FAIL", "compileClasspath", "Could not resolve org.x:y:1."));

        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res);
        assertEquals(List.of("project :app, configuration compileClasspath: Could not resolve org.x:y:1."), res.failures);
    }

    @Test
    void configurationsAreRankedFromMainCompileToOther() {
        assertEquals(Artifact.MAIN_COMPILE, GradleResolver.configurationRank("compileClasspath"));
        assertEquals(Artifact.MAIN_RUNTIME, GradleResolver.configurationRank("runtimeClasspath"));
        assertEquals(Artifact.TEST_COMPILE, GradleResolver.configurationRank("testCompileClasspath"));
        assertEquals(Artifact.TEST_RUNTIME, GradleResolver.configurationRank("testRuntimeClasspath"));
        assertEquals(Artifact.OTHER_COMPILE, GradleResolver.configurationRank("jmhCompileClasspath"));
        assertEquals(Artifact.OTHER_RUNTIME, GradleResolver.configurationRank("jmhRuntimeClasspath"));
        assertEquals(Artifact.OTHER, GradleResolver.configurationRank("annotationProcessor"));
    }

    @Test
    void aProjectOutsideTheBuildMakesTheListLocal() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Path out = Files.createDirectories(dir.resolve("out-outside"));
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", root.toString()));
        Files.writeString(out.resolve("lib.tsv"), line("PROJECT", ":lib", dir.resolve("lib").toString()));
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res);
        assertTrue(GradleResolver.leavesRoot(res, root));
    }

    @Test
    void projectsInsideTheBuildKeepTheListShared() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Path out = Files.createDirectories(dir.resolve("out-inside"));
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", root.toString()));
        Files.writeString(out.resolve("sub.tsv"), line("PROJECT", ":sub", root.resolve("sub").toString()));
        Files.writeString(out.resolve("x.tsv"), line("PROJECT", ":x", root.resolve("x").toString()));
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res);
        assertFalse(GradleResolver.leavesRoot(res, root));
    }

    @Test
    void aDirectoryThatOnlyStartsWithTheRootsNameIsOutside() throws IOException {
        Path root = Files.createDirectories(dir.resolve("app"));
        Path out = Files.createDirectories(dir.resolve("out-prefix"));
        Files.writeString(out.resolve("root.tsv"), line("PROJECT", ":", root.toString()));
        Files.writeString(out.resolve("app2.tsv"), line("PROJECT", ":app2", dir.resolve("app2").toString()));
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res);
        assertTrue(GradleResolver.leavesRoot(res, root));
    }

    @Test
    void credentialsInFailuresAreHidden() throws IOException {
        Path out = Files.createDirectories(dir.resolve("secret-out"));
        Files.writeString(out.resolve("root.tsv"), "PROJECT\t:\t" + dir + "\n"
                + "FAIL\tcompileClasspath\tCould not get resource 'http://bob:S3cretPw@h/x.pom'\n");
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res);
        assertTrue(res.failures.get(0).contains("'http://***@h/x.pom'"), res.failures.toString());
    }
}
