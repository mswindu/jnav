package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.index.ZipsAccess;
import dev.jnav.workspace.Workspace;
import dev.jnav.workspace.WorkspacesAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Questions about classes of the project itself, wherever its sources lie. "Not a dependency, add it to the build file" is
 * the worst answer to them: the agent would look for a library that does not exist.
 */
class OwnClassesTest {
    private static final String ADD_IT = "Add the dependency to the build file";
    private static final String BY_FILE_NAME = "jnav knows the project's own classes by the names of their files";

    @TempDir
    Path dir;

    @AfterEach
    void closeJars() throws InterruptedException {
        ZipsAccess.closeAll();
    }

    /** Only the name and the folders of the file matter: jnav does not read it. */
    private void source(String path) throws IOException {
        Path f = dir.resolve(path);
        Files.createDirectories(f.getParent());
        Files.writeString(f, "");
    }

    private Workspace workspace(Artifact... artifacts) throws IOException {
        TestBuilds.build(dir, artifacts);
        return new Workspace(dir, false);
    }

    private static String explain(Workspace ws, String error) {
        return ExplainError.run(ws.index(Duration.ofSeconds(10)), ws, error, Style.CLI);
    }

    /** What javac says about a class it does not find. */
    private static String missing(String name) {
        return "App.java:9: error: cannot find symbol\n  symbol:   class " + name + "\n  location: class com.app.App\n";
    }

    private static String lookup(Workspace ws, String query) {
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.CLI);
    }

    private static String code(Workspace ws, String className) {
        return SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, className, null, null, null, null, Style.CLI);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "src/main/java/com/app/Shop.java", "src/test/java/com/app/Shop.java", "api/src/integrationTest/java/com/app/Shop.java",
            "src/main/java21/com/app/Shop.java", "clients/src/generated/java/com/app/Shop.java", "tools/build/src/main/java/com/app/Shop.java"})
    void aJavaClassOfTheProjectIsAnsweredWithItsFile(String path) throws IOException {
        if (path.startsWith("tools/build")) source("tools/build/build.gradle"); // a module, not the output of a build
        source(path);
        Workspace ws = workspace();

        for (String query : new String[] {"com.app.Shop", "Shop", "app.Shop", "Shop.open"}) {
            String out = lookup(ws, query);
            assertTrue(out.contains("is a class of this project, not a library"), query + ": " + out);
            assertTrue(out.contains("com.app.Shop  ->  " + path), query + ": " + out);
        }
    }

    /** The file may declare no class of its name ({@code Navigation.kt} with functions only), so the answer does not say so. */
    @ParameterizedTest
    @ValueSource(strings = {
            "src/main/kotlin/com/app/Shop.kt", "src/main/java/com/app/Shop.kt", "app/src/androidTest/java/com/app/Shop.kt",
            "src/commonMain/kotlin/com/app/Shop.kt", "src/jvmMain/kotlin/com/app/Shop.jvm.kt", "src/main/scala/com/app/Shop.scala",
            "src/main/scala-2.13/com/app/Shop.scala", "src/test/groovy/com/app/Shop.groovy"})
    void aFileInAnotherLanguageIsNamed(String path) throws IOException {
        source(path);
        Workspace ws = workspace();

        for (String query : new String[] {"com.app.Shop", "Shop", "app.Shop", "Shop.open"}) {
            String out = lookup(ws, query);
            assertTrue(out.contains("is not in the project's dependencies or the JDK, but the project itself has a source file with this name"), query + ": " + out);
            assertTrue(out.contains("com.app.Shop  ->  " + path), query + ": " + out);
            assertFalse(out.contains("not a library") || out.contains(ADD_IT), query + ": " + out);
        }
    }

    @Test
    void theClassOfTheFunctionsInAKotlinFileIsThatFile() throws IOException {
        source("src/main/kotlin/com/app/Application.kt");
        source("src/main/java/com/app/Other.java");
        Workspace ws = workspace();
        assertTrue(lookup(ws, "com.app.ApplicationKt").contains("->  src/main/kotlin/com/app/Application.kt"), lookup(ws, "com.app.ApplicationKt"));
        assertFalse(lookup(ws, "com.app.OtherKt").contains("Other.java"), lookup(ws, "com.app.OtherKt"));
    }

    /** Nothing marks where the package begins there, so the answer has the path only. */
    @ParameterizedTest
    @ValueSource(strings = {
            "app/build/generated/sources/annotationProcessor/java/main/com/app/QShop.java",
            "build/generated/ksp/main/kotlin/com/app/QShop.kt",
            "build/generated-src/antlr/main/com/app/QShop.java",
            "app/target/generated-sources/annotations/com/app/QShop.java",
            "target/generated-test-sources/test-annotations/com/app/QShop.java"})
    void aGeneratedClassIsAnsweredWithItsFile(String path) throws IOException {
        source(path);
        Workspace ws = workspace();

        for (String query : new String[] {"com.app.QShop", "QShop"}) {
            String out = lookup(ws, query);
            assertTrue(out.startsWith("'" + query + "' is "), query + ": " + out);
            assertTrue(out.contains("\n- " + path + "\n"), query + ": " + out);
        }
    }

    @Test
    void theImportOfAGeneratedClassIsNotInvented() throws IOException {
        source("target/generated-sources/annotations/com/app/QShop.java");
        Workspace ws = workspace();
        String out = explain(ws, missing("QShop"));
        assertTrue(out.contains("target/generated-sources/annotations/com/app/QShop.java"), out);
        assertFalse(out.contains("import"), out);
    }

    /** {@code import com.app.Checkout;} would be wrong for CheckoutKt, and the file may declare no class Checkout at all. */
    @Test
    void onlyTheImportOfAJavaClassIsGiven() throws IOException {
        source("src/main/kotlin/com/app/Checkout.kt");
        source("src/main/java/com/app/OrderDesk.java");
        Workspace ws = workspace();
        for (String name : new String[] {"Checkout", "CheckoutKt"}) {
            String out = explain(ws, missing(name));
            assertTrue(out.contains("The project itself has a source file with this name") && out.contains("Checkout.kt"), out);
            assertFalse(out.contains("import") || out.contains("A class of this project"), out);
        }
        assertTrue(explain(ws, missing("OrderDesk")).contains("  import com.app.OrderDesk;\n"), explain(ws, missing("OrderDesk")));
    }

    @Test
    void aMemberOfAClassInKotlinIsLookedForInTheFile() throws IOException {
        source("src/main/kotlin/com/app/Shop.kt");
        String out = explain(workspace(), "App.java:9: error: cannot find symbol\n  symbol:   method open()\n"
                + "  location: variable shop of type Shop\n");
        assertTrue(out.contains("the project itself has a source file with this name") && out.contains("src/main/kotlin/com/app/Shop.kt"), out);
        assertFalse(out.contains("is a class of this project"), out);
    }

    /** The agent wrote the class, or the build generated it, after the index was built. */
    @Test
    void aFileWrittenMeanwhileIsFound() throws Exception {
        Workspace ws = workspace();
        assertTrue(lookup(ws, "com.app.Fresh").startsWith("Nothing named"), lookup(ws, "com.app.Fresh"));
        source("src/main/java/com/app/Fresh.java");
        source("build/generated/sources/x/com/app/Made.java");
        WorkspacesAccess.forgetLastCheck(ws);
        assertTrue(lookup(ws, "com.app.Fresh").contains("->  src/main/java/com/app/Fresh.java"), lookup(ws, "com.app.Fresh"));
        assertTrue(lookup(ws, "Made").contains("build/generated/sources/x/com/app/Made.java"), lookup(ws, "Made"));
    }

    @Test
    void anErrorAboutAFileWrittenMeanwhileNamesIt() throws Exception {
        Workspace ws = workspace();
        String type = "App.java:9: error: cannot find symbol\n  symbol:   method open()\n  location: variable s of type FreshThree\n";
        explain(ws, missing("FreshOne")); // builds the index

        source("src/main/java/com/one/FreshOne.java");
        WorkspacesAccess.forgetLastCheck(ws);
        assertTrue(explain(ws, missing("FreshOne")).contains("src/main/java/com/one/FreshOne.java"), "class");
        source("src/main/java/com/two/FreshTwo.java");
        WorkspacesAccess.forgetLastCheck(ws);
        assertTrue(explain(ws, "App.java:3: error: package com.two does not exist\n").contains("(src/main/java/com/two)"), "package");
        source("src/main/java/com/three/FreshThree.java");
        WorkspacesAccess.forgetLastCheck(ws);
        assertTrue(explain(ws, type).contains("src/main/java/com/three/FreshThree.java"), "member");
    }

    /** The missing dependencies may have a class of that simple name; a class of the same full name they do not have. */
    @Test
    void theNoteAboutMissingDependenciesStays() throws IOException {
        source("src/main/java/com/app/OrderDesk.java");
        source("src/main/kotlin/com/app/Shop.kt");
        TestBuilds.settingsGradle(dir, "");
        Workspace ws = new Workspace(dir, false);
        for (String query : new String[] {"OrderDesk", "Shop", "com.app.Shop"}) {
            for (String out : List.of(lookup(ws, query), code(ws, query))) {
                assertTrue(out.contains("source file") && out.contains("results may be incomplete"), query + ": " + out);
            }
        }
        for (String out : List.of(lookup(ws, "com.app.OrderDesk"), code(ws, "com.app.OrderDesk"))) {
            assertTrue(out.contains("is a class of this project"), out);
            assertFalse(out.contains("results may be incomplete"), out);
        }
    }

    @Test
    void aFolderOfAPackageMayBeNamedLikeTheOutputOfABuild() throws IOException {
        source("src/main/java/com/app/build/target/Shop.java");
        String out = lookup(workspace(), "com.app.build.target.Shop");
        assertTrue(out.contains("com.app.build.target.Shop  ->  src/main/java/com/app/build/target/Shop.java"), out);
    }

    @ParameterizedTest
    @ValueSource(strings = {"src/main/resources/com/app/Shop.java", "src/main/webapp/node_modules/x/java/com/app/Shop.java",
            "node_modules/x/src/main/java/com/app/Shop.java", "build/tmp/com/app/Shop.java", "src/main/kotlin/com/app/Shop.txt"})
    void otherFilesAreNoClassesOfTheProject(String path) throws IOException {
        source(path);
        String out = lookup(workspace(), "com.app.Shop");
        assertTrue(out.startsWith("Nothing named 'com.app.Shop' was found"), out);
        assertFalse(out.contains(path), out);
    }

    @Test
    void theClassOfTheMainCodeComesFirst() throws IOException {
        source("src/androidTest/kotlin/com/app/Shop.kt");
        source("src/main/kotlin/com/app/Shop.kt");
        String out = lookup(workspace(), "com.app.Shop");
        int main = out.indexOf("src/main/kotlin/com/app/Shop.kt");
        int test = out.indexOf("src/androidTest/kotlin/com/app/Shop.kt");
        assertTrue(main > 0 && test > main, out);
    }

    /** Kotlin allows folders without the common part of the packages, and an agent may guess a wrong package. */
    @ParameterizedTest
    @CsvSource({"src/main/kotlin/Application.kt, com.app.Application", "src/main/kotlin/order/Service.kt, com.app.order.Service",
            "src/main/java/com/app/order/Service.java, com.app.Service",
            "target/generated-sources/x/com/app/v2/Model.java, com.app.Model"})
    void aFileOfThatNameInAnotherFolderIsNamed(String path, String query) throws IOException {
        source(path);
        String out = lookup(workspace(), query);
        assertTrue(out.startsWith("Nothing named '" + query + "' was found"), out);
        // first the file, then what to do if it is not the one: the name may be that of a library class
        int own = out.indexOf("The project itself has a source file with this name");
        assertTrue(own > 0 && out.indexOf(path) > own, out);
        assertTrue(out.indexOf("Otherwise: no class at all in package") > own && out.contains(ADD_IT), out);
    }

    @Test
    void aClassInAFileOfAnotherNameIsNotCalledAMissingDependency() throws IOException {
        source("app/src/main/kotlin/com/app/ui/MainActivity.kt");
        String out = lookup(workspace(), "com.app.ui.UiState");
        int own = out.indexOf("The project itself has code in package com.app.ui (app/src/main/kotlin/com/app/ui), but no source file of this name");
        assertTrue(own > 0 && out.indexOf("Otherwise: no class at all in package com.app.ui") > own, out);
    }

    /** One line more in the negative answers of such projects only: a fifth of the classes of a Kotlin app is in files of another name. */
    @Test
    void aProjectInKotlinSaysThatItsClassesAreKnownByFileName() throws IOException {
        source("src/main/kotlin/com/app/Dtos.kt");
        Workspace ws = workspace();
        assertTrue(lookup(ws, "OrderDto").contains(BY_FILE_NAME), lookup(ws, "OrderDto"));
        assertTrue(lookup(ws, "org.other.OrderDto").contains(BY_FILE_NAME), lookup(ws, "org.other.OrderDto"));
        // a package of the JDK or of a library is not the project's
        assertFalse(lookup(ws, "java.util.OrderDto").contains(BY_FILE_NAME), lookup(ws, "java.util.OrderDto"));
    }

    @Test
    void aProjectInJavaKeepsTheShortAnswer() throws IOException {
        source("src/main/java/com/app/Shop.java");
        source("src/test/groovy/com/app/ShopSpec.groovy");
        String out = lookup(workspace(), "org.other.Zzyzx");
        assertEquals("Nothing named 'org.other.Zzyzx' was found in the project's dependencies or the JDK.\n"
                + "No class at all in package org.other: the library that has it is not a dependency of this project. "
                + "Add the dependency to the build file first (the user may need to approve it).\n", out.substring(0, out.indexOf("Searched ")));
    }

    /** A test may replace a class of a library with its own of the same name: the library's is still the one to show. */
    @Test
    void aTestClassDoesNotHideTheClassOfAJar() throws IOException {
        source("src/test/java/org/x/Tool.java");
        Path jar = TestBuilds.toolJar(dir.resolve("libs"));
        String out = lookup(workspace(TestBuilds.localJar("libs/x-1.jar", jar)), "org.x.Tool");
        assertTrue(out.contains("From: libs/x-1.jar"), out);
        assertTrue(out.contains("The project itself also has a class with this name"), out);
    }

    /** A fat jar the build makes and names by file: its copy of the project's own code may be older than the sources. */
    @ParameterizedTest
    @ValueSource(strings = {"src/main/java/org/x/Tool.java", "src/main/kotlin/org/x/Tool.kt"})
    void ownCodeInAJarOfTheBuildIsStillOwnCode(String path) throws IOException {
        source(path);
        Path jar = TestBuilds.toolJar(dir.resolve("libs"));
        String out = lookup(workspace(TestBuilds.localJar("libs/x-1.jar", jar)), "org.x.Tool");
        assertTrue(out.startsWith("'org.x.Tool' is ") && out.contains("->  " + path), out);
        assertFalse(out.contains("From: "), out);
    }

    @Test
    void aMissingPackageThatIsTheProjectsOwnIsNoMissingLibrary() throws IOException {
        source("core/src/main/java/com/app/core/Engine.java");
        Workspace ws = workspace();
        String out = explain(ws, "App.java:3: error: package com.app.core does not exist\n");
        int own = out.indexOf("The project itself has code in package com.app.core (core/src/main/java/com/app/core)");
        assertTrue(own > 0 && out.indexOf("Add the library") > own, out);
    }

    @Test
    void theCodeOfAProjectClassIsReadInItsFile() throws IOException {
        source("src/test/kotlin/com/app/ShopTest.kt");
        Workspace ws = workspace();
        String out = code(ws, "com.app.ShopTest");
        assertTrue(out.contains("com.app.ShopTest  ->  src/test/kotlin/com/app/ShopTest.kt"), out);
    }

    @Test
    void aJarWithTheSameClassNamesTheFileToo() throws IOException {
        source("src/main/kotlin/com/app/Widget.kt");
        Path jar = TestBuilds.jar(Files.createDirectories(dir.resolve("libs")), "y-1",
                Map.of("org/y/Widget.java", "package org.y; public class Widget {}"));
        String out = lookup(workspace(TestBuilds.mainDep("org.y:y:1", jar)), "Widget");
        assertTrue(out.contains("Full name: org.y.Widget"), out);
        assertTrue(out.contains("The project itself also has a source file with this name"), out);
        assertTrue(out.contains("com.app.Widget  ->  src/main/kotlin/com/app/Widget.kt"), out);
    }
}
