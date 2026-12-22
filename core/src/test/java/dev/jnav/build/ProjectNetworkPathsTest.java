package dev.jnav.build;

import dev.jnav.config.MavenConfig;
import dev.jnav.config.Trust;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Opening {@code \\host\share\x} makes Windows log in to that host: a project must not get jnav to do that before the
 * user trusted it. The share here is this machine's own {@code \\localhost\C$}.
 */
@EnabledOnOs(OS.WINDOWS)
class ProjectNetworkPathsTest {
    @TempDir
    Path dir;
    private Path project;
    /** The directory {@code share} of {@link #dir} as a network path, with a settings.xml in it. */
    private Path share;

    @BeforeEach
    void projectAndShare() throws IOException {
        project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("pom.xml"), "<project><artifactId>x</artifactId></project>");
        Path local = Files.createDirectories(dir.resolve("share"));
        settings(local, "first-repo");
        share = network(local);
        assumeTrue(Files.isRegularFile(share.resolve("settings.xml")), "no access to " + share);
    }

    @AfterEach
    void cleanUp() throws IOException {
        Files.deleteIfExists(MavenConfig.file());
        Trust.remove(project);
    }

    private static Path network(Path local) {
        String s = local.toAbsolutePath().toString();
        return Path.of("\\\\localhost\\" + s.charAt(0) + "$" + s.substring(2));
    }

    private static void settings(Path in, String repository) throws IOException {
        Files.writeString(in.resolve("settings.xml"), "<settings><localRepository>C:/" + repository + "</localRepository></settings>");
    }

    private void mavenConfig(String settings) throws IOException {
        Files.writeString(Files.createDirectories(project.resolve(".mvn")).resolve("maven.config"), "-s\n" + settings + "\n");
    }

    private void ideaOption(String option, String value) throws IOException {
        Files.writeString(Files.createDirectories(project.resolve(".idea")).resolve("workspace.xml"), """
                <project version="4"><component name="MavenImportPreferences"><option name="generalSettings"><MavenGeneralSettings>
                <option name="%s" value="%s"/></MavenGeneralSettings></option></component></project>
                """.formatted(option, value));
    }

    private String key() {
        return BuildInputs.key(new BuildRoot(project, BuildRoot.Kind.MAVEN));
    }

    private String described() {
        return String.join("\n", MavenSetup.detect(project).describe());
    }

    @Test
    void settingsTheProjectPutsOnTheNetworkAreNotOpenedBeforeTrust() throws IOException {
        mavenConfig(share.resolve("settings.xml").toString());
        assertFalse(described().contains("first-repo"), described());
        assertTrue(described().contains("not opened"), described());
        assertFalse(described().contains("DOES NOT EXIST"), described());
    }

    @Test
    void theyAreUsedOnceTheBuildIsTrusted() throws IOException {
        mavenConfig(share.resolve("settings.xml").toString());
        Trust.add(project);
        assertTrue(described().contains("first-repo"), described());
    }

    @Test
    void theKeyHasTheirPathNotTheirContentTrustedOrNot() throws IOException {
        mavenConfig(share.resolve("settings.xml").toString());
        String before = key();
        settings(dir.resolve("share"), "second-repo");
        assertEquals(before, key());
        Trust.add(project);
        assertEquals(before, key(), "a trusted build and its untrusted copies share the list");
        mavenConfig(share.resolve("other.xml").toString());
        assertNotEquals(before, key());
    }

    /** The key is computed before anyone trusted the project, so the content must not matter: it was not read. */
    @Test
    void filesThatBuildFilesNameOnTheNetworkAreNotOpened() throws IOException {
        Path local = dir.resolve("share");
        for (String f : List.of("x.xml", "x.json", "x.gradle")) Files.writeString(local.resolve(f), "first");
        String unc = share.toString().replace('\\', '/');
        Files.writeString(project.resolve("pom.xml"), "<project><modules><module>" + unc + "/x.xml</module></modules></project>");
        Files.writeString(project.resolve("build.gradle"), "apply from: '" + unc + "/x.gradle'\n"
                + "def d = new groovy.json.JsonSlurper().parse(new File('" + unc + "/x.json'))\nincludeBuild('" + unc + "')\n");
        BuildRoot gradle = new BuildRoot(project, BuildRoot.Kind.GRADLE);
        String mavenKey = key();
        String gradleKey = BuildInputs.key(gradle);
        for (String f : List.of("x.xml", "x.json", "x.gradle")) Files.writeString(local.resolve(f), "second");
        assertEquals(mavenKey, key());
        assertEquals(gradleKey, BuildInputs.key(gradle));
    }

    /** A folder in the path may be a link to a share, inside the project or beside it in the same repository. */
    @Test
    void filesBehindALinkToTheNetworkAreNotOpened() throws IOException {
        Files.writeString(dir.resolve("share/x.json"), "first");
        Files.writeString(dir.resolve("share/x.gradle"), "first");
        try {
            Files.createSymbolicLink(project.resolve("config"), share);
            Files.createSymbolicLink(dir.resolve("beside"), share);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "cannot create links here: " + e);
        }
        Files.writeString(project.resolve("build.gradle"), "apply from: '../beside/x.gradle'\n"
                + "def d = new groovy.json.JsonSlurper().parse(file('config/x.json'))\n");
        BuildRoot gradle = new BuildRoot(project, BuildRoot.Kind.GRADLE);
        String before = BuildInputs.key(gradle);
        Files.writeString(dir.resolve("share/x.json"), "second");
        Files.writeString(dir.resolve("share/x.gradle"), "second");
        assertEquals(before, BuildInputs.key(gradle));
    }

    @Test
    void ideaSettingsAndMavenOnTheNetworkAreNotOpenedBeforeTrust() throws IOException {
        // an IDEA path cannot hold the $ of this machine's share; "not opened" is said without looking whether a file exists
        String missing = "\\\\localhost\\no-such-share\\";
        ideaOption("userSettingsFile", missing + "settings.xml");
        assertTrue(described().contains(missing + "settings.xml (IntelliJ IDEA settings in " + project.resolve(".idea") + ") - not opened"), described());
        String before = key();
        ideaOption("userSettingsFile", missing + "other.xml");
        assertNotEquals(before, key());

        ideaOption("mavenHome", missing + "maven");
        assertTrue(described().contains("Maven chosen in IDEA: " + missing + "maven"), described());
    }

    @Test
    void settingsTheUserPutOnTheNetworkAreOpened() throws IOException {
        MavenConfig.update(project, new MavenConfig.Entry(share.resolve("settings.xml").toString(), null, null, null, null, null, null));
        assertTrue(described().contains("first-repo"), described());
        String before = key();
        settings(dir.resolve("share"), "second-repo");
        assertNotEquals(before, key());
    }

    @Test
    void aProjectOnAShareUsesItsOwnFiles() throws IOException {
        settings(project, "own-repo");
        mavenConfig("settings.xml");
        Path there = network(project);
        assertTrue(String.join("\n", MavenSetup.detect(there).describe()).contains("own-repo"));
    }

    @Test
    void linksToTheNetworkAreNotFollowed() throws IOException {
        Path repo = Files.createDirectories(dir.resolve("linked"));
        Path outside = Files.createDirectories(dir.resolve("share").resolve("build"));
        Files.writeString(outside.resolve("pom.xml"), "<project/>");
        link(repo.resolve("pom.xml"), network(outside).resolve("pom.xml"));
        link(repo.resolve("sub"), network(outside));
        assertEquals(List.of(), BuildDiscovery.discover(repo));

        Path other = Files.createDirectories(dir.resolve("local-link"));
        link(other.resolve("pom.xml"), project.resolve("pom.xml"));
        assertEquals(1, BuildDiscovery.discover(other).size(), "a link on this machine is followed");
    }

    @Test
    void settingsBehindALinkToTheNetworkAreNotOpenedBeforeTrust() throws IOException {
        link(project.resolve("link"), share);
        mavenConfig("link/settings.xml");
        assertFalse(described().contains("first-repo"), described());
        String before = key();
        settings(dir.resolve("share"), "second-repo");
        assertEquals(before, key());
        Trust.add(project);
        assertTrue(described().contains("second-repo"), described());
    }

    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "this user may not create links: " + e);
        }
    }

    @Test
    void aJarNamedByFileOnTheNetworkIsOpenedOnlyAfterTrust() throws IOException {
        Path jar = Files.writeString(dir.resolve("share/lib.jar"), "");
        Artifact named = new Artifact("lib.jar", share.resolve("lib.jar").toString(), null, 0, "compileClasspath", true);
        ResolvedBuild list = new ResolvedBuild(project.toString(), "k", 0, List.of(named), List.of(), null, List.of(), 17, null);
        assertTrue(Files.exists(jar));
        assertEquals(List.of(named), list.absentJars(project));
        Trust.add(project);
        assertEquals(List.of(), list.absentJars(project));
    }

    @Test
    void aFolderOfJarsLinkedToTheNetworkIsNotOpenedBeforeTrust() throws IOException {
        Files.writeString(dir.resolve("share/lib.jar"), "");
        link(project.resolve("libs"), share);
        Artifact named = new Artifact("libs/lib.jar", project.resolve("libs/lib.jar").toString(), null, 0, "compileClasspath", true);
        ResolvedBuild list = new ResolvedBuild(project.toString(), "k", 0, List.of(named), List.of(), null, List.of(), 17, null);
        assertEquals(List.of(named), list.absentJars(project));
        Trust.add(project);
        assertEquals(List.of(), list.absentJars(project));
    }
}
