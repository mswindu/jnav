package dev.jnav.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MavenTargetTest {
    @TempDir
    Path root;

    private void pom(Path dir, String body) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("pom.xml"), "<project>" + body + "</project>");
    }

    @Test
    void releaseFromParentPropertiesAndCompilerPlugin() throws IOException {
        pom(root, "<groupId>g</groupId><artifactId>parent</artifactId><version>1</version>"
                + "<properties><java.version>21</java.version><maven.compiler.release>${java.version}</maven.compiler.release></properties>");
        pom(root.resolve("a"), "<parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version></parent><artifactId>a</artifactId>");
        pom(root.resolve("b"), "<parent><groupId>g</groupId><artifactId>parent</artifactId><version>1</version></parent><artifactId>b</artifactId>"
                + "<build><plugins><plugin><artifactId>maven-compiler-plugin</artifactId>"
                + "<configuration><release>17</release></configuration></plugin></plugins></build>");
        assertEquals(17, MavenTarget.of(root, root.resolve("repo"))); // the lowest module wins
    }

    @Test
    void legacyTargetAndUnknown() throws IOException {
        pom(root, "<artifactId>x</artifactId><properties><maven.compiler.target>1.8</maven.compiler.target></properties>");
        assertEquals(8, MavenTarget.of(root, root.resolve("repo")));
        Path other = root.resolve("none");
        pom(other, "<artifactId>y</artifactId>");
        assertNull(MavenTarget.of(other, root.resolve("repo")));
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
        assertEquals(8, res.javaRelease);
    }
}
