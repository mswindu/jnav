package dev.jnav.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MavenTargetTest {
    @TempDir
    Path root;

    private void pom(Path dir, String body) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("pom.xml"), "<project>" + body + "</project>");
    }

    private static List<ResolvedBuild.Module> modules(Path project, Path localRepo, String... folders) {
        Resolution res = new Resolution();
        for (String folder : folders) res.module(project.resolve(folder).toString()).pom = project.resolve(folder).resolve("pom.xml");
        MavenTarget.read(res.modules, localRepo);
        return res.modules(project);
    }

    private List<Integer> releases(String... folders) {
        return modules(root, root.resolve("repo"), folders).stream().map(ResolvedBuild.Module::javaRelease).toList();
    }

    /** Of the only module of a build. */
    private static Integer release(Path project, Path localRepo) {
        return modules(project, localRepo, "").get(0).javaRelease();
    }

    /** A list of versions often has a parent of its own, with the Java of another decade. */
    @Test
    void aModuleWithoutCodeHasNoRelease() throws IOException {
        pom(root, "<artifactId>x</artifactId><packaging>pom</packaging><properties><maven.compiler.release>7</maven.compiler.release></properties>");
        pom(root.resolve("app"), "<artifactId>app</artifactId><properties><maven.compiler.release>17</maven.compiler.release></properties>");
        assertEquals(List.of(new ResolvedBuild.Module("", null, true), new ResolvedBuild.Module("app", 17, false),
                new ResolvedBuild.Module("gone", null, false)), modules(root, root.resolve("repo"), "", "app", "gone"));
    }

    @Test
    void releaseFromParentPropertiesAndCompilerPlugin() throws IOException {
        pom(root, "<groupId>g</groupId><artifactId>parent</artifactId><version>1</version>"
                + "<properties><java.version>21</java.version><maven.compiler.release>${java.version}</maven.compiler.release></properties>");
        pom(root.resolve("a"), "<parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version></parent><artifactId>a</artifactId>");
        pom(root.resolve("b"), "<parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version></parent><artifactId>b</artifactId>"
                + "<build><plugins><plugin><artifactId>maven-compiler-plugin</artifactId>"
                + "<configuration><release>17</release></configuration></plugin></plugins></build>");
        assertEquals(List.of(21, 17), releases("a", "b"));
    }

    @Test
    void legacyTargetAndUnknown() throws IOException {
        pom(root, "<artifactId>x</artifactId><properties><maven.compiler.target>1.8</maven.compiler.target></properties>");
        assertEquals(8, release(root, root.resolve("repo")));
        Path other = root.resolve("none");
        pom(other, "<artifactId>y</artifactId>");
        assertNull(release(other, root.resolve("repo")));
    }

    @Test
    void gradleOutputGivesRanksScopesAndRelease() throws IOException {
        Path out = Files.createDirectories(root.resolve("out"));
        Path jar = root.resolve("a.jar");
        Files.write(jar, new byte[] {1});
        Files.writeString(out.resolve("root.tsv"), String.join("\n",
                "PROJECT\t:\t/x", "RELEASE\t17",
                "CONF\tintegrationTestCompileClasspath", "ART\tg:a:1\t" + jar,
                "CONF\ttestRuntimeClasspath", "ART\tg:a:1\t" + jar), java.nio.charset.StandardCharsets.UTF_8);
        Files.writeString(out.resolve("_app.tsv"), "PROJECT\t:app\t/x/app\nRELEASE\t1.8\n", java.nio.charset.StandardCharsets.UTF_8);
        Resolution res = new Resolution();
        GradleResolver.parseOutput(out, res, root);
        List<Artifact> as = res.artifacts();
        assertEquals(Artifact.TEST_RUNTIME, as.get(0).rank());
        assertEquals("testRuntimeClasspath", as.get(0).scope());
        assertEquals(List.of(new ResolvedBuild.Module("", 17, false), new ResolvedBuild.Module("app", 8, false)), res.modules(Path.of("/x")));
    }

    /** As with {@code spring-boot-starter-parent}: the parent is no file of the project. */
    @Test
    void releaseFromParentsInTheLocalRepository() throws IOException {
        Path repo = root.resolve("repo");
        String parent = "<parent><groupId>org.corp</groupId><artifactId>%s</artifactId><version>3.1</version><relativePath/></parent>";
        Files.createDirectories(repo.resolve("org/corp/starter/3.1"));
        Files.writeString(repo.resolve("org/corp/starter/3.1/starter-3.1.pom"), "<project>" + parent.formatted("base") + "<artifactId>starter</artifactId></project>");
        Files.createDirectories(repo.resolve("org/corp/base/3.1"));
        Files.writeString(repo.resolve("org/corp/base/3.1/base-3.1.pom"), "<project><artifactId>base</artifactId><properties><java.version>17</java.version>"
                + "<maven.compiler.release>${java.version}</maven.compiler.release></properties></project>");
        Path app = root.resolve("app");
        pom(app, parent.formatted("starter") + "<artifactId>app</artifactId>");
        assertEquals(17, release(app, repo));
        // the project's own property wins
        pom(app, parent.formatted("starter") + "<artifactId>app</artifactId><properties><java.version>21</java.version></properties>");
        assertEquals(21, release(app, repo));
        assertNull(release(app, root.resolve("empty-repo")), "an unknown parent may set it: no claim");
    }

    @Test
    void aFileAboveTheProjectThatIsNotTheParentIsNotTakenForIt() throws IOException {
        pom(root, "<artifactId>other</artifactId><properties><maven.compiler.release>8</maven.compiler.release></properties>");
        Path app = root.resolve("app");
        pom(app, "<parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version></parent><artifactId>app</artifactId>");
        assertNull(release(app, root.resolve("repo")));
    }

    @Test
    void theCompilerPluginOfTheParentAndOfPluginManagementCounts() throws IOException {
        String plugin = "<plugins><plugin><artifactId>maven-compiler-plugin</artifactId><configuration><release>%s</release></configuration></plugin></plugins>";
        String parent = "<parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version></parent><artifactId>app</artifactId>";
        pom(root, "<artifactId>parent</artifactId><build><pluginManagement>" + plugin.formatted("11") + "</pluginManagement></build>");
        pom(root.resolve("app"), parent);
        assertEquals(11, release(root.resolve("app"), root.resolve("repo")));
        // nearer to the code wins
        pom(root, "<artifactId>parent</artifactId><build><pluginManagement>" + plugin.formatted("11") + "</pluginManagement>" + plugin.formatted("17") + "</build>");
        assertEquals(17, release(root.resolve("app"), root.resolve("repo")));
        pom(root.resolve("app"), parent + "<build>" + plugin.formatted("21") + "</build>");
        assertEquals(21, release(root.resolve("app"), root.resolve("repo")));
    }

    @Test
    void theParentIsFoundInAnotherDirectoryAndOnlyWhereThePomSays() throws IOException {
        pom(root.resolve("conf"), "<artifactId>parent</artifactId><properties><maven.compiler.release>17</maven.compiler.release></properties>");
        String app = "<parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version><relativePath>%s</relativePath></parent><artifactId>app</artifactId>";
        for (String there : new String[] {"../conf", "../conf/pom.xml"}) {
            pom(root.resolve("app"), app.formatted(there));
            assertEquals(17, release(root.resolve("app"), root.resolve("repo")), there);
        }
        pom(root, "<artifactId>parent</artifactId><properties><maven.compiler.release>8</maven.compiler.release></properties>");
        pom(root.resolve("app"), app.formatted("")); // empty: from the repository only
        assertNull(release(root.resolve("app"), root.resolve("repo")));
    }

    /** POMs are read before the user trusts the project. */
    @Test
    void aPomCannotMakeJnavReadOrLoadOtherFiles() throws IOException {
        Path secret = Files.writeString(root.resolve("secret.txt"), "17");
        Path app = Files.createDirectories(root.resolve("app"));
        Files.writeString(app.resolve("pom.xml"), "<!DOCTYPE project [<!ENTITY x SYSTEM \"" + secret.toUri() + "\">]>"
                + "<project><artifactId>a</artifactId><properties><maven.compiler.release>&x;</maven.compiler.release></properties></project>");
        assertNull(release(app, root.resolve("repo")));
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Files.writeString(app.resolve("pom.xml"), "<!DOCTYPE project SYSTEM \"http://127.0.0.1:" + server.getLocalPort() + "/x.dtd\">"
                    + "<project><artifactId>a</artifactId><properties><maven.compiler.release>17</maven.compiler.release></properties></project>");
            server.setSoTimeout(300);
            release(app, root.resolve("repo"));
            assertThrows(java.net.SocketTimeoutException.class, server::accept, "jnav opened a connection");
        }
    }
}
