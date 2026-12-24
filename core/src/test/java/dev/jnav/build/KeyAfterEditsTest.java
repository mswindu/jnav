package dev.jnav.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The key of a build that jnav has seen before: what the text of a file says is kept while the text is the same. After any edit
 * the key must be the one of a copy of the build that is seen for the first time, else an outdated list of jars is served.
 */
class KeyAfterEditsTest {
    private static final String GRADLE = "rootProject.name = 'app'\n";

    @TempDir
    Path dir;
    private int copies;

    private Path app() {
        return dir.resolve("app");
    }

    private void write(String file, String content) throws IOException {
        Path f = app().resolve(file).normalize();
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    private static String key(Path root) {
        boolean maven = Files.exists(root.resolve("pom.xml"));
        return BuildInputs.key(new BuildRoot(root, maven ? BuildRoot.Kind.MAVEN : BuildRoot.Kind.GRADLE));
    }

    /** The key now, which must be the one of a copy in a new place. */
    private String keyAsOfACopy() throws IOException {
        String key = key(app());
        Path copy = dir.resolve("copy" + copies++).resolve("app");
        try (Stream<Path> files = Files.walk(app())) {
            for (Path f : files.toList()) {
                Path to = copy.resolve(app().relativize(f).toString());
                if (Files.isDirectory(f)) Files.createDirectories(to);
                else Files.copy(f, to);
            }
        }
        assertEquals(key(copy), key, "the key of a build seen before differs from that of a fresh copy");
        return key;
    }

    private static String pom(String version) {
        return "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>a</artifactId><version>1</version><dependencies>"
                + "<dependency><groupId>x</groupId><artifactId>y</artifactId><version>" + version + "</version></dependency></dependencies></project>";
    }

    /** The date and the size say nothing: archives and some tools give all files one date. */
    @Test
    void aVersionOfTheSameLengthAndDate() throws IOException {
        write("pom.xml", pom("1.0.1"));
        FileTime date = Files.getLastModifiedTime(app().resolve("pom.xml"));
        String before = keyAsOfACopy();
        write("pom.xml", pom("1.0.2"));
        Files.setLastModifiedTime(app().resolve("pom.xml"), date);
        assertNotEquals(before, keyAsOfACopy());
        write("pom.xml", pom("1.0.1"));
        assertEquals(before, keyAsOfACopy());
    }

    @Test
    void onlyTheTextOfAChangedFileIsSearchedAgain() throws IOException {
        write("settings.gradle", GRADLE + "include 'lib'");
        write("lib/build.gradle", "dependencies { api 'x:y:1' }");
        key(app());
        Map<String, BuildFile> before = BuildInputs.lastFiles(app());
        write("lib/build.gradle", "dependencies { api 'x:y:2' }");
        key(app());
        Map<String, BuildFile> after = BuildInputs.lastFiles(app());
        String settings = app().resolve("settings.gradle").toString();
        String lib = app().resolve("lib/build.gradle").toString();
        assertEquals(Set.of(settings, lib), after.keySet());
        assertSame(before.get(settings), after.get(settings));
        assertNotSame(before.get(lib), after.get(lib));
    }

    @Test
    void aFileDeletedAndRestored() throws IOException {
        write("settings.gradle", GRADLE + "include 'lib'");
        write("lib/build.gradle", "dependencies { api 'x:y:1' }");
        String before = keyAsOfACopy();
        Files.delete(app().resolve("lib/build.gradle"));
        assertNotEquals(before, keyAsOfACopy());
        write("lib/build.gradle", "dependencies { api 'x:y:1' }");
        assertEquals(before, keyAsOfACopy());
    }

    /** Maven takes {@code ../pom.xml} as the parent if there is one: the POM that says so by saying nothing stays the same. */
    @Test
    void aParentPomThatAppears() throws IOException {
        write("pom.xml", "<project><parent><groupId>g</groupId><artifactId>p</artifactId><version>1</version></parent>"
                + "<artifactId>a</artifactId></project>");
        String alone = key(app());
        write("../pom.xml", pom("1"));
        String withParent = key(app());
        assertNotEquals(alone, withParent);
        write("../pom.xml", pom("2"));
        assertNotEquals(withParent, key(app()));
        Files.delete(dir.resolve("pom.xml"));
        assertEquals(alone, key(app()));
    }

    @Test
    void dataThatAnUnchangedScriptReads() throws IOException {
        write("settings.gradle", GRADLE);
        write("build.gradle", "def deps = new groovy.json.JsonSlurper().parse(file('deps.json'))");
        String without = keyAsOfACopy();
        write("deps.json", "{\"a\": 1}");
        String first = keyAsOfACopy();
        write("deps.json", "{\"a\": 2}");
        String second = keyAsOfACopy();
        assertEquals(3, Stream.of(without, first, second).distinct().count());
        Files.delete(app().resolve("deps.json"));
        assertEquals(without, keyAsOfACopy());
    }

    /** A file that one script writes is no input, though another script, which did not change, reads it. */
    @Test
    void dataThatIsNoLongerWritten() throws IOException {
        write("settings.gradle", GRADLE);
        write("build.gradle", "def p = new Properties(); p.load(file('version.properties').newReader())");
        write("count.gradle", "p.store(file('version.properties').newWriter(), null)");
        write("version.properties", "a=1");
        String written = keyAsOfACopy();
        write("version.properties", "a=2");
        assertEquals(written, keyAsOfACopy());
        write("count.gradle", "");
        String readOnly = keyAsOfACopy();
        write("version.properties", "a=3");
        assertNotEquals(readOnly, keyAsOfACopy());
    }

    /** A folder with such a name is output, and its files no input, unless it is a module. */
    @Test
    void aFolderNamedBuildThatBecomesAModule() throws IOException {
        write("settings.gradle", GRADLE);
        write("build.gradle", "def deps = new groovy.json.JsonSlurper().parse(file('tools/build/deps.json'))");
        write("tools/build/deps.json", "1");
        String output = keyAsOfACopy();
        write("tools/build/deps.json", "2");
        assertEquals(output, keyAsOfACopy());
        write("tools/build/build.gradle", "");
        String module = keyAsOfACopy();
        write("tools/build/deps.json", "3");
        assertNotEquals(module, keyAsOfACopy());
    }

    @Test
    void aPomThatAppearsWhereAnUnchangedOneNamesIt() throws IOException {
        write("pom.xml", "<project><artifactId>a</artifactId><modules><module>src/tool</module></modules></project>");
        String without = keyAsOfACopy();
        write("src/tool/pom.xml", pom("1"));
        String with = keyAsOfACopy();
        assertNotEquals(without, with);
        write("src/tool/pom.xml", pom("2"));
        assertNotEquals(with, keyAsOfACopy());
    }

    @Test
    void codeOfAPluginInAnIncludedBuild() throws IOException {
        write("settings.gradle.kts", "includeBuild(\"plug\")");
        write("plug/settings.gradle.kts", "");
        write("plug/build.gradle.kts", "plugins { `kotlin-dsl` }");
        write("plug/src/main/kotlin/conv.gradle.kts", "dependencies { api(\"x:y:1\") }");
        String before = keyAsOfACopy();
        write("plug/src/main/kotlin/conv.gradle.kts", "dependencies { api(\"x:y:2\") }");
        assertNotEquals(before, keyAsOfACopy());
        // without the plugin the same code is no input
        write("plug/build.gradle.kts", "plugins { java }");
        String noPlugin = keyAsOfACopy();
        write("plug/src/main/kotlin/conv.gradle.kts", "");
        assertEquals(noPlugin, keyAsOfACopy());
    }

    /** Names in another case are the same path on Windows, but only {@code build.gradle} is a build script to Gradle and jnav. */
    @Test
    void aBuildFileRenamedToAnotherCase() throws IOException {
        write("settings.gradle", GRADLE + "includeBuild 'plug'");
        write("plug/settings.gradle", "");
        write("plug/Build.gradle", "plugins { id 'java-gradle-plugin' }");
        write("plug/src/main/java/Plug.java", "class Plug {}");
        keyAsOfACopy();
        Files.move(app().resolve("plug/Build.gradle"), app().resolve("plug/renamed"));
        Files.move(app().resolve("plug/renamed"), app().resolve("plug/build.gradle"));
        String renamed = keyAsOfACopy();
        write("plug/src/main/java/Plug.java", "class Plug { String dependency = \"x:y:1\"; }");
        assertNotEquals(renamed, keyAsOfACopy());
    }

    /** What lies outside a build depends on the build: {@code ../shared} of the inner one is a part of the outer one. */
    @Test
    void aFileThatBelongsToTwoBuilds() throws IOException {
        write("settings.gradle", GRADLE);
        write("shared/versions.gradle", "ext.a = 1");
        write("tool/settings.gradle", "rootProject.name = 'tool'");
        write("tool/build.gradle", "apply from: '../shared/versions.gradle'");
        String outer = keyAsOfACopy();
        String inner = key(app().resolve("tool"));
        assertEquals(outer, keyAsOfACopy());
        write("shared/versions.gradle", "ext.a = 2");
        assertNotEquals(inner, key(app().resolve("tool")));
        assertNotEquals(outer, keyAsOfACopy());
    }

    @Test
    void callsAtTheSameTimeGetTheSameKey() throws Exception {
        write("settings.gradle", GRADLE);
        for (int i = 0; i < 20; i++) write("m" + i + "/build.gradle", "dependencies { api 'x:y:1." + i + "' }");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 10; round++) {
                write("m" + round + "/build.gradle", "dependencies { api 'x:y:2." + round + "' }");
                List<Future<String>> keys = new ArrayList<>();
                for (int i = 0; i < 4; i++) keys.add(pool.submit(() -> key(app())));
                String expected = keyAsOfACopy();
                for (Future<String> k : keys) assertEquals(expected, k.get());
            }
        } finally {
            pool.shutdown();
        }
    }
}
