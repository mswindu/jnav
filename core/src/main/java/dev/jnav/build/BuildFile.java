package dev.jnav.build;

import dev.jnav.util.Hashing;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What the text of a build file says about the inputs of the build. Finding it takes a dozen patterns, which was most of the
 * work of a cache key, and the key is computed again every few seconds while an agent works. So it is kept until the content changes.
 * Only what the root of the build, the path and the text decide: whether a file that is named here exists is asked for every key.
 *
 * @param hash             of the content
 * @param takesDirectories a jar put into a folder may be a new dependency, see {@link BuildInputs}
 * @param poms             POMs or folders of modules that a POM names
 * @param data             files of data that a script names, if it reads or writes any
 * @param writesData       the script writes files
 * @param includedBuilds   paths of the builds that a script includes
 * @param makesPlugins     the build script of a module with Gradle plugins
 */
record BuildFile(String hash, OutsidePaths.Found outside, boolean takesDirectories, List<String> poms, List<String> data,
                 boolean writesData, List<String> includedBuilds, boolean makesPlugins) {
    /** {@code fileTree("libs")} and the like: a jar put there is a new dependency without a change of any build file. */
    private static final Pattern TAKES_DIRECTORIES = Pattern.compile("\\b(?:fileTree|asFileTree|listFiles|flatDir)\\b|\\.list\\(");
    private static final Pattern SCRIPT = Pattern.compile(".*\\.(?:gradle|kts|kt|java|groovy)");
    /** A script that reads files of data. Others only pass their names on, as the configuration of a linter. */
    private static final Pattern READS_DATA = Pattern.compile("JsonSlurper|YamlSlurper|ObjectMapper|\\bProperties\\s*\\(|\\.load\\s*\\("
            + "|\\.text\\b|readText|readLines|fileContents|[iI]nputStream|withReader");
    /** A script that writes files, as one that counts up a version in {@code version.properties} each time it runs. */
    private static final Pattern WRITES_DATA = Pattern.compile("\\.store\\s*\\(|\\.write\\w*\\s*\\(|[wW]riter\\b"
            + "|(?<!ByteArray)OutputStream|\\boutputStream|\\.text\\s*=(?!=)|\\.setText\\s*\\(");
    /** {@code "gradle/versions.json"}, {@code "$rootDir/versions.json"}. */
    private static final Pattern NAMED_DATA = Pattern.compile("[\"'](?:\\$\\{?[\\w.]+}?/)?([^\"'$\\r\\n]{1,200}" + BuildInputs.DATA + ")[\"']");
    private static final Pattern INCLUDED_BUILD = Pattern.compile("\\bincludeBuild\\s*\\(?\\s*[\"']([^\"'$\\r\\n]+)[\"']");
    /** The build script of a module with Gradle plugins, also of script plugins ({@code src/main/kotlin/x.gradle.kts}). */
    private static final Pattern MAKES_PLUGINS = Pattern.compile("kotlin-dsl|plugins\\.kotlin\\.dsl|(?:java|groovy)-gradle-plugin"
            + "|\\bgradlePlugin\\b|gradleApi\\(\\)|gradleKotlinDsl\\(\\)");
    private static final Pattern NAMED_POM = Pattern.compile("<(?:module|relativePath)>([^<]+)</");

    /** @param last what is known of the file from before, or null; returned if the content is still the same */
    static BuildFile of(Path root, Path file, byte[] content, BuildFile last) {
        String hash = new Hashing().add(content).hex();
        if (last != null && last.hash.equals(hash)) return last;

        String text = new String(content, StandardCharsets.UTF_8);
        String name = file.getFileName().toString();
        boolean script = SCRIPT.matcher(name).matches();
        boolean writes = script && WRITES_DATA.matcher(text).find();
        boolean usesData = writes || script && READS_DATA.matcher(text).find();
        return new BuildFile(hash, OutsidePaths.of(root, file, text), TAKES_DIRECTORIES.matcher(text).find(),
                name.endsWith(".xml") ? names(NAMED_POM, text) : List.of(),
                usesData ? names(NAMED_DATA, text) : List.of(), writes,
                script ? names(INCLUDED_BUILD, text) : List.of(),
                name.startsWith("build.gradle") && MAKES_PLUGINS.matcher(text).find());
    }

    private static List<String> names(Pattern pattern, String text) {
        return pattern.matcher(text).results().map(m -> m.group(1)).toList();
    }
}
