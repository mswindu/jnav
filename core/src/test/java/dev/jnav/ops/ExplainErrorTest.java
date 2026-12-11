package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ZipsAccess;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExplainErrorTest {
    /** A workspace with two builds: "app" has the library jars, "other" has none. */
    @TempDir
    static Path base;
    private static Workspace ws;
    private static ClassIndex ix;

    @TempDir
    Path dir;

    @BeforeAll
    static void buildWorkspace() throws IOException {
        Path repo = Files.createDirectories(base.resolve("repo"));
        Path lib = TestBuilds.jarWithSources(repo, "lib-1.0", Map.of("org/lib/Greeter.java", TestBuilds.GREETER));
        Path clients = TestBuilds.jar(repo, "clients-1.0", Map.of(
                "org/a/Client.java", "package org.a; public class Client { public void connect() {} }",
                "org/b/Client.java", "package org.b; public class Client { public void send(String s) {} }",
                "jakarta/widgets/Widget.java", "package jakarta.widgets; public class Widget {}"));
        Path testlib = TestBuilds.jar(repo, "testlib-1.0", Map.of(
                "org/testonly/Fixture.java", "package org.testonly; public class Fixture {}"));

        Path app = base.resolve("ws").resolve("app");
        Path own = Files.createDirectories(app.resolve("src/main/java/com/app"));
        Files.writeString(own.resolve("Own.java"), "package com.app; public class Own {}");
        TestBuilds.build(app,
                TestBuilds.mainDep("org.lib:lib:1.0", lib),
                TestBuilds.mainDep("org.clients:clients:1.0", clients),
                TestBuilds.testDep("org.testonly:testlib:1.0", testlib));
        TestBuilds.build(base.resolve("ws").resolve("other"));

        ws = new Workspace(base.resolve("ws"), false);
        ix = ws.index(Duration.ofSeconds(10));
    }

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private static String explain(String compilerOutput) {
        return ExplainError.run(ix, ws, compilerOutput, Style.CLI);
    }

    /** The error line Maven prints for a file: on Windows {@code /C:/x/Foo.java}. */
    private static String mavenError(Path file, String message) {
        String path = File.separatorChar == '\\' ? "/" + file.toString().replace('\\', '/') : file.toString();
        return "[ERROR] " + path + ":[1,1] " + message;
    }

    @Test
    void javacGradleAndMavenFormats() {
        String out = String.join("\n",
                "C:\\work\\App.java:12: error: cannot find symbol",
                "        client.timeout(5);",
                "              ^",
                "  symbol:   method timeout(int)",
                "  location: variable client of type org.x.Client<String>",
                "[ERROR] /w/App.java:[20,13] method readValue in class com.f.ObjectMapper cannot be applied to given types;",
                "[ERROR]   required: java.lang.String,java.lang.Class<T>",
                "[ERROR]   found:    int",
                "App.java:3: error: package javax.persistence does not exist",
                "App.java:4: error: no suitable constructor found for Foo(String,int)",
                "Impl.java:1: error: Impl is not abstract and does not override abstract method run(String) in org.x.Task");
        List<ExplainError.Problem> ps = ExplainError.parse(out);
        assertEquals(5, ps.size());

        assertEquals("symbol:method", ps.get(0).kind());
        assertEquals("org.x.Client", ps.get(0).type());
        assertEquals("timeout", ps.get(0).name());
        assertEquals("App.java:12", ps.get(0).where());

        assertEquals("apply", ps.get(1).kind());
        assertEquals("com.f.ObjectMapper", ps.get(1).type());
        assertEquals("readValue", ps.get(1).name());
        assertEquals(1, ps.get(1).argCount());
        assertEquals("App.java:20", ps.get(1).where());

        assertEquals("package", ps.get(2).kind());
        assertEquals("javax.persistence", ps.get(2).type());

        assertEquals("<init>", ps.get(3).name());
        assertEquals("Foo", ps.get(3).type());
        assertEquals(2, ps.get(3).argCount());

        assertEquals("abstract", ps.get(4).kind());
        assertEquals("org.x.Task", ps.get(4).type());
    }

    @Test
    void missingMethodShowsSimilarMembers() {
        String out = explain("""
                App.java:5: error: cannot find symbol
                        g.helo("x");
                         ^
                  symbol:   method helo(String)
                  location: variable g of type org.lib.Greeter
                """);
        assertTrue(out.contains("org.lib.Greeter (org.lib:lib:1.0 (build: app)) has no member 'helo'"), out);
        assertTrue(out.contains("Similar members:"), out);
        assertTrue(out.contains("hello(String"), out);
    }

    @Test
    void wrongArgumentsShowTheOverloadsWithThatArgumentCount() {
        String out = explain("""
                [ERROR] /w/App.java:[20,13] method hello in class org.lib.Greeter cannot be applied to given types;
                [ERROR]   required: java.lang.String
                [ERROR]   found:    java.lang.String,int
                """);
        assertTrue(out.contains("Overloads of org.lib.Greeter.hello with 2 parameters:"), out);
        assertTrue(out.contains("public String hello(String, int)"), out);
        assertTrue(out.contains("(1 other overloads take a different number of parameters)"), out);
    }

    @Test
    void wrongArgumentsWithNoOverloadOfThatCountShowAllOverloads() {
        String out = explain("""
                [ERROR] /w/App.java:[20,13] method hello in class org.lib.Greeter cannot be applied to given types;
                [ERROR]   required: java.lang.String
                [ERROR]   found:    java.lang.String,int,int
                """);
        assertTrue(out.contains("Overloads of org.lib.Greeter.hello (none of them takes 3 parameters, as in the failing call):"), out);
    }

    @Test
    void noSuitableConstructorShowsTheConstructors() {
        String out = explain("App.java:4: error: no suitable constructor found for Greeter(int,int)");
        assertTrue(out.contains("Constructors of org.lib.Greeter"), out);
        assertTrue(out.contains("none of them takes 2 parameters"), out);
        assertTrue(out.contains("Code: jnav lookup \"new org.lib.Greeter\""), out);
    }

    @Test
    void missingVariableThatIsAFieldSaysTheFieldExists() {
        String out = explain("""
                App.java:7: error: cannot find symbol
                  symbol:   variable LIMIT
                  location: class org.lib.Greeter
                """);
        assertTrue(out.contains("Field exists: public static final int LIMIT"), out);
    }

    @Test
    void notImplementedAbstractMethodListsTheMethodsToImplement() {
        String out = explain("Impl.java:1: error: Impl is not abstract and does not override abstract method run() in java.lang.Runnable");
        assertTrue(out.contains("Abstract methods of java.lang.Runnable"), out);
        assertTrue(out.contains("void run()"), out);
    }

    @Test
    void ofTwoClassesWithTheSameSimpleNameTheOneWithTheMemberIsChosen() {
        String out = explain("""
                App.java:9: error: cannot find symbol
                  symbol:   method send(String)
                  location: class Client
                """);
        assertTrue(out.contains("Overloads of org.b.Client.send"), out);
    }

    @Test
    void projectClassIsNamedWithItsSourceFile() {
        String out = explain("""
                App.java:9: error: cannot find symbol
                  symbol:   method foo()
                  location: class com.app.Own
                """);
        assertTrue(out.contains("com.app.Own is a class of this project"), out);
        assertTrue(out.contains("app/src/main/java/com/app/Own.java"), out);
    }

    @Test
    void jdkPackageNamesItsModule() {
        String out = explain("App.java:3: error: package java.sql does not exist");
        assertTrue(out.contains("Package java.sql is part of the JDK (module java.sql)"), out);
    }

    @Test
    void packageOfADependencyNamesTheJar() {
        String out = explain("App.java:3: error: package org.lib does not exist");
        assertTrue(out.contains("Package org.lib is in:"), out);
        assertTrue(out.contains("org.lib:lib:1.0"), out);
        assertTrue(out.contains("e.g. org.lib.Greeter"), out);
    }

    @Test
    void missingPackageSuggestsOneWithTheSameLastName() {
        String out = explain("App.java:3: error: package javax.widgets does not exist");
        assertTrue(out.contains("No package javax.widgets on the project's classpath"), out);
        assertTrue(out.contains("jakarta.widgets"), out);
    }

    @Test
    void packageOfAnotherBuildIsNotADependencyOfTheFailingFile() {
        Path file = base.resolve("ws/other/src/main/java/App.java");
        String out = explain(mavenError(file, "package org.lib does not exist"));
        assertTrue(out.contains("It is NOT a dependency of build other, where the failing file is: add org.lib:lib:1.0"), out);
    }

    private static String explainIn(Workspace w, String compilerOutput) {
        return ExplainError.run(w.index(Duration.ofSeconds(10)), w, compilerOutput, Style.CLI);
    }

    private static Workspace indexed(Path start) {
        Workspace w = new Workspace(start, false);
        w.index(Duration.ofSeconds(10));
        return w;
    }

    @Test
    void packageOfADependencyNamesOnlyBuildsOfThisWorkspace() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        TestBuilds.build(dir.resolve("foreign"), TestBuilds.mainDep(TestBuilds.TOOL, x));
        indexed(dir.resolve("foreign"));
        Path app = dir.resolve("ws/app");
        TestBuilds.build(app, TestBuilds.mainDep(TestBuilds.TOOL, x));

        String out = explainIn(new Workspace(dir.resolve("ws"), false),
                mavenError(app.resolve("src/main/java/App.java"), "package org.x does not exist"));
        assertTrue(out.contains("Package org.x is in:"), out);
        assertTrue(out.contains("  org.x:x:1 (build: app)   e.g. org.x.Tool\n"), out);
        assertTrue(out.contains("It is on the main compile classpath of build app."), out);
        assertFalse(out.contains("foreign"), out);
    }

    @Test
    void packageWithAnotherScopeInEachBuildIsMarkedPerBuild() throws IOException {
        Path x = TestBuilds.toolJar(dir.resolve("repo"));
        Path one = dir.resolve("ws/one");
        TestBuilds.build(one, TestBuilds.testDep(TestBuilds.TOOL, x));
        TestBuilds.build(dir.resolve("ws/two"), TestBuilds.mainDep(TestBuilds.TOOL, x));

        String out = explainIn(new Workspace(dir.resolve("ws"), false),
                mavenError(one.resolve("src/main/java/App.java"), "package org.x does not exist"));
        assertTrue(out.contains("  org.x:x:1 (build: one, two) [in one: test classpath only: NOT available to main code]   e.g. org.x.Tool\n"), out);
        assertTrue(out.contains("In build one it is test classpath only"), out);
    }

    @Test
    void packageOnlyInTestScopeAdvisesToChangeTheScopeOfThatJar() {
        Path file = base.resolve("ws/app/src/main/java/App.java");
        String out = explain(mavenError(file, "package org.testonly does not exist"));
        assertTrue(out.contains("In build app it is test classpath only"), out);
        assertTrue(out.contains("of org.testonly:testlib:1.0 to compile / implementation"), out);
    }

    @Test
    void packageOnTheMainClasspathPointsAtTheModule() {
        Path file = base.resolve("ws/app/src/main/java/App.java");
        String out = explain(mavenError(file, "package org.lib does not exist"));
        assertTrue(out.contains("It is on the main compile classpath of build app"), out);
    }

    @Test
    void scopeAdviceNamesTheJarWithTheClosestScope() throws IOException {
        // Both jars have the package; the test-only one comes first on the classpath, the runtime one has the better scope.
        Path repo = Files.createDirectories(dir.resolve("repo"));
        Path testJar = TestBuilds.jar(repo, "t-1", Map.of("org/split/Common.java", "package org.split; public class Common {}"));
        Path runtimeJar = Files.copy(testJar, repo.resolve("r-1.jar"));
        Path build = dir.resolve("split");
        TestBuilds.build(build,
                TestBuilds.testDep("org.t:t:1", testJar),
                new Artifact("org.r:r:1", runtimeJar.toString(), null, Artifact.MAIN_RUNTIME, "runtimeClasspath"));
        Workspace split = new Workspace(build, false);

        String out = ExplainError.run(split.index(Duration.ofSeconds(10)), split,
                mavenError(build.resolve("src/main/java/App.java"), "package org.split does not exist"), Style.CLI);
        assertTrue(out.contains("In build split it is runtime only: NOT on the compile classpath of main code"), out);
        assertTrue(out.contains("change the scope (Maven) or configuration (Gradle) of org.r:r:1 to compile"), out);
    }

    @Test
    void namesOfOnlyDotsOrDollarsAreExplainedAsNotFound() {
        String out = explain("""
                App.java:3: error: cannot find symbol
                  symbol:   class $
                  location: class App
                App.java:4: error: cannot find symbol
                  symbol:   method run()
                  location: class $$
                App.java:5: error: package . does not exist
                """);
        assertTrue(out.contains("No class '$' on the project's classpath."), out);
        assertTrue(out.contains("$$ is not a class from the dependencies or the JDK"), out);
        assertTrue(out.contains("No package . on the project's classpath"), out);
    }

    @Test
    void atMostEightProblemsAreParsed() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 10; i++) lines.add("App.java:" + i + ": error: package p" + i + " does not exist");
        assertEquals(8, ExplainError.parse(String.join("\n", lines)).size());
    }

    @Test
    void theSameErrorTwiceIsOneProblem() {
        String out = "App.java:3: error: package javax.persistence does not exist\n"
                + "App.java:3: error: package javax.persistence does not exist\n";
        assertEquals(1, ExplainError.parse(out).size());
    }

    /**
     * Windows PowerShell 5.1 turns the first stderr line of a native program into an ErrorRecord and prints its
     * position block after it (captured from {@code node err.js 2>&1}); the block pushed {@code location:} away.
     */
    private static String powerShellBlock(String command, String position) {
        return String.join("\n",
                command + " : C:\\w\\App.java:10: error: cannot find symbol",
                position,
                "+ \"--- redirect (> 2>&1):\"; node err2.js > r2.log 2>&1; Get-Content r2. ...",
                "+                           ~~~~~~~~~~~~~~~~~~~~~~~~~~",
                "    + CategoryInfo          : NotSpecified: (C:\\w\\App.java:1...not find symbol:String) [], RemoteException",
                "    + FullyQualifiedErrorId : NativeCommandError",
                " ",
                "        m.readValues(\"x\", Foo.class);",
                "         ^",
                "  symbol:   method readValues(String,Class<Foo>)",
                "  location: variable m of type com.f.ObjectMapper",
                "1 error");
    }

    private static void assertReadValues(List<ExplainError.Problem> ps) {
        assertEquals(1, ps.size(), ps.toString());
        assertEquals("symbol:method", ps.get(0).kind());
        assertEquals("com.f.ObjectMapper", ps.get(0).type());
        assertEquals("readValues", ps.get(0).name());
        assertEquals("App.java:10", ps.get(0).where());
    }

    @Test
    void outputPassedThroughWindowsPowerShellIsRead() {
        assertReadValues(ExplainError.parse("> Task :compileJava\n" + powerShellBlock("node", "At line:8 char:27")));
        assertReadValues(ExplainError.parse(powerShellBlock("node", "At line:8 char:27").replace("\n", "\r\n")));
        assertReadValues(ExplainError.parse(powerShellBlock("java.exe", "At C:\\b.ps1:3 char:1")));
        // the position line is localized
        for (String position : new String[] {"строка:1 знак:1", "In Zeile:8 Zeichen:27", "Ligne:1 : 1"}) {
            assertReadValues(ExplainError.parse(powerShellBlock("gradlew.bat", position)));
        }
    }

    @Test
    void aPowerShellBlockThatRepeatsTheWholeErrorIsRead() {
        // with a short path CategoryInfo is not shortened and itself reads like the error
        String out = String.join("\n",
                "javac.exe : App.java:10: error: cannot find symbol",
                "At line:1 char:1",
                "+ javac App.java 2>&1 | jnav explain-error",
                "+ ~~~~~~~~~~~~~~~~~~~",
                "    + CategoryInfo          : NotSpecified: (App.java:10: error: cannot find symbol:String) [], RemoteException",
                "    + FullyQualifiedErrorId : NativeCommandError",
                " ",
                "  symbol:   method readValues(String,Class<Foo>)",
                "  location: variable m of type com.f.ObjectMapper");
        assertReadValues(ExplainError.parse(out));
    }

    @Test
    void aPowerShellBlockWrappedAtTheWindowWidthIsRead() {
        // captured from Windows PowerShell 5.1, 120 columns: the message and CategoryInfo are wrapped
        String out = String.join("\n",
                "node : C:\\Users\\someone\\IdeaProjects\\very-long-project-name\\module-with-long-name\\src\\main\\java\\com\\example\\deep\\packag",
                "e\\App.java:10: error: cannot find symbol",
                "At line:3 char:1",
                "+ node long.js > long.log 2>&1; Get-Content long.log | ForEach-Object { ...",
                "+ ~~~~~~~~~~~~~~~~~~~~~~~~~~~~",
                "    + CategoryInfo          : NotSpecified: (C:\\Users\\someon...not find symbol:String) [], RemoteExcept",
                "   ion",
                "    + FullyQualifiedErrorId : NativeCommandError",
                " ",
                "        m.readValues(\"x\", Foo.class);",
                "         ^",
                "  symbol:   method readValues(String,Class<Foo>)",
                "  location: variable m of type com.f.ObjectMapper");
        assertReadValues(ExplainError.parse(out));
    }

    @Test
    void aWrappedPositionLineIsNotTakenForThePartOfTheMessage() {
        String position = "At C:\\Users\\someone\\IdeaProjects\\very-long-project-name\\scripts\\build\\all\\modules\\with\\a\\long\\name\\build-all-modules.p";
        String out = String.join("\n",
                "javac.exe : C:\\w\\App.java:3: error: cannot access com.foo.Bar",
                position,
                "s1:3 char:1",
                "+ javac App.java 2>&1",
                "+ ~~~~~~~~~~~~~~~~~~~",
                "    + CategoryInfo          : NotSpecified: (C:\\w\\App.java:3...ccess com.foo.Bar:String) [], RemoteException",
                "    + FullyQualifiedErrorId : NativeCommandError",
                " ",
                "  class file for com.foo.Bar not found");
        List<ExplainError.Problem> ps = ExplainError.parse(out);
        assertEquals(1, ps.size(), ps.toString());
        assertEquals("access", ps.get(0).kind());
        assertEquals("com.foo.Bar", ps.get(0).type());
        assertEquals("App.java:3", ps.get(0).where());
    }

    @Test
    void everyPowerShellBlockIsRemoved() {
        String first = powerShellBlock("node", "At line:8 char:27").replace("1 error", "");
        String second = powerShellBlock("node", "At line:9 char:1")
                .replace("App.java:10", "Other.java:20").replace("readValues", "writeValues");
        List<ExplainError.Problem> ps = ExplainError.parse(first + "\n" + second);
        assertEquals(2, ps.size(), ps.toString());
        assertEquals("App.java:10", ps.get(0).where());
        assertEquals("Other.java:20", ps.get(1).where());
        assertEquals("com.f.ObjectMapper", ps.get(1).type());
    }

    @Test
    void aPowerShellBlockWithoutItsFirstLineDoesNotHideTheErrorBelow() {
        String out = String.join("\n",
                "+ ~~~~~~~~~~~~~~~~~~~",
                "    + CategoryInfo          : NotSpecified: (App.java:9: error: cannot find symbol:String) [], RemoteException",
                "    + FullyQualifiedErrorId : NativeCommandError",
                "C:\\w\\App.java:10: error: cannot find symbol",
                "  symbol:   method readValues(String,Class<Foo>)",
                "  location: variable m of type com.f.ObjectMapper");
        assertReadValues(ExplainError.parse(out));
    }

    @Test
    void aPowerShellBlockOnAnotherLineDoesNotHideTheErrorsBelow() {
        String out = String.join("\n",
                "javac.exe : warning: [options] system modules path not set in conjunction with -source 17",
                "At line:1 char:1",
                "+ .\\gradlew.bat build 2>&1 | jnav explain-error",
                "+ ~~~~~~~~~~~~~~~~~~~~~~~~~~",
                "    + CategoryInfo          : NotSpecified: (warning: [opti... with -source 17:String) [], RemoteException",
                "    + FullyQualifiedErrorId : NativeCommandError",
                " ",
                "C:\\w\\App.java:10: error: cannot find symbol",
                "        m.readValues(\"x\", Foo.class);",
                "         ^",
                "  symbol:   method readValues(String,Class<Foo>)",
                "  location: variable m of type com.f.ObjectMapper",
                "C:\\w\\App.java:11: error: cannot find symbol",
                "        m.writeValues(\"x\");",
                "         ^",
                "  symbol:   method writeValues(String)",
                "  location: variable m of type com.f.ObjectMapper");
        List<ExplainError.Problem> ps = ExplainError.parse(out);
        assertEquals(2, ps.size(), ps.toString());
        assertEquals("com.f.ObjectMapper", ps.get(0).type());
        assertEquals("com.f.ObjectMapper", ps.get(1).type());
        assertEquals("App.java:11", ps.get(1).where());
    }

    @Test
    void linesWithAColonOrAPlusOutsideAPowerShellBlockAreKept() {
        String out = String.join("\n",
                "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile (default-compile) on project app: Compilation failure",
                "+ some : text",
                "C:\\w\\App.java:10: error: cannot find symbol",
                "  symbol:   method readValues(String,Class<Foo>)",
                "  location: variable m of type com.f.ObjectMapper");
        assertReadValues(ExplainError.parse(out));
    }

    @Test
    void theLocationIsFoundBelowLinesOfOtherOutput() {
        // a long source line wrapped by the console, or lines another task printed in between
        List<String> lines = new ArrayList<>(List.of("C:\\w\\App.java:10: error: cannot find symbol"));
        for (int i = 0; i < 10; i++) lines.add("        .then(x -> x.call(" + i + "))");
        lines.add("  symbol:   method readValues(String,Class<Foo>)");
        lines.add("  location: variable m of type com.f.ObjectMapper");
        assertReadValues(ExplainError.parse(String.join("\n", lines)));
    }

    @Test
    void outputWithoutSupportedErrorsListsWhatIsSupported() {
        assertTrue(explain("").startsWith("No supported compile errors found."), explain(""));
        assertTrue(explain("BUILD FAILED in 2s").startsWith("No supported compile errors found."));
    }
}
