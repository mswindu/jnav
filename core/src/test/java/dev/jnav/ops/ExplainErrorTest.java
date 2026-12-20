package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.build.Artifact;
import dev.jnav.index.ClassIndex;
import dev.jnav.index.ZipsAccess;
import dev.jnav.util.Dirs;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExplainErrorTest {
    /** A project file that imports RestClient and calls a missing method of its Builder on line 7. */
    private static final String USES_CLIENT = """
            package com.app;

            import org.web.RestClient;

            public class UsesClient {
                void call() {
                    RestClient.builder().zzz();
                }
            }""";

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
                // a static helper whose work moved into its arguments, as ModelOptionsUtils.merge in Spring AI 2
                "org/opts/OptionsUtils.java", "package org.opts; public class OptionsUtils { public static int size(Options o) { return 0; } }",
                "org/opts/Options.java", """
                        package org.opts;
                        public class Options {
                            public String getModel() { return null; }
                            public void setModel(String model) {}
                            public boolean isStrict() { return false; }
                            public Options issue() { return this; }
                            public Options mutate() { return this; }
                            public Options mutate(String model) { return this; }
                            public int hashCode() { return 1; }
                        }""",
                "org/opts/Plain.java", "package org.opts; public class Plain { public int getX() { return 0; } }",
                "jakarta/widgets/Widget.java", "package jakarta.widgets; public class Widget {}"));
        Path testlib = TestBuilds.jar(repo, "testlib-1.0", Map.of(
                "org/testonly/Fixture.java", "package org.testonly; public class Fixture {}"));

        // Two libraries with a nested Builder each, as Spring's RestClient.Builder and WebClient.Builder
        Path web = TestBuilds.jar(repo, "web-1.0", Map.of("org/web/RestClient.java", """
                package org.web;
                public interface RestClient {
                    static Builder builder() { return null; }
                    interface Builder {
                        Builder baseUrl(String url);
                        Builder baseUrl(java.net.URI url);
                        Builder defaultHeaders(java.util.function.Consumer<String> headers);
                        RestClient build();
                    }
                }""", "org/web2/WebClient.java", """
                package org.web2;
                public interface WebClient {
                    static Builder builder() { return null; }
                    interface Builder {
                        Builder baseUrl(String url);
                        WebClient build();
                    }
                }""", "org/x1/Gadget.java", "package org.x1; public class Gadget {}",
                "org/h1/Handler.java", "package org.h1; public class Handler {}",
                "org/h2/Handler.java", "package org.h2; public class Handler extends Base {}",
                "org/h2/Base.java", "package org.h2; public class Base { public void handle(String event) {} }",
                "org/x2/impl/Gadget.java", "package org.x2.impl; public class Gadget { public Gadget(int size) {} public void spin(int n) {} }",
                "org/json/Mapper.java", """
                package org.json;
                public class Mapper {
                    public <T> T readValue(String content, Class<T> type) { return null; }
                    public <T> T readValue(java.io.File src, Class<T> type) { return null; }
                }"""));
        // Many other classes named Builder, ranked before the libraries' nested ones (top-level, public API): a real
        // classpath has hundreds; with these the right class is not among the first candidates on any JDK.
        Map<String, String> fill = new HashMap<>();
        for (int i = 0; i < 30; i++) fill.put("org/fill/p" + i + "/Builder.java", "package org.fill.p" + i + "; public class Builder {}");
        Path filler = TestBuilds.jar(repo, "fill-1.0", fill);

        Path app = base.resolve("ws").resolve("app");
        Path own = Files.createDirectories(app.resolve("src/main/java/com/app"));
        Files.writeString(own.resolve("Own.java"), "package com.app; public class Own {}");
        Files.writeString(own.resolve("UsesClient.java"), USES_CLIENT);
        Files.writeString(own.resolve("NoImports.java"), """
                package com.app;

                public class NoImports {
                    void call(Object b) {
                        b.toString();
                    }
                }""");
        Files.writeString(own.resolve("Dup.java"), "package com.app;\nimport org.web.RestClient;\npublic class Dup {}");
        Path other = Files.createDirectories(app.resolve("src/main/java/com/app/other"));
        Files.writeString(other.resolve("Dup.java"), "package com.app.other;\nimport org.web2.WebClient;\npublic class Dup {}");
        Path outside = Files.createDirectories(base.resolve("outside"));
        Files.writeString(outside.resolve("Outside.java"), USES_CLIENT.replace("UsesClient", "Outside"));
        Path spaced = Files.createDirectories(app.resolve("extra dir"));
        Files.writeString(spaced.resolve("Spaced.java"), USES_CLIENT.replace("UsesClient", "Spaced"));
        TestBuilds.build(app,
                TestBuilds.mainDep("org.lib:lib:1.0", lib),
                TestBuilds.mainDep("org.clients:clients:1.0", clients),
                TestBuilds.mainDep("org.web:web:1.0", web),
                TestBuilds.mainDep("org.fill:fill:1.0", filler),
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

    /** Maven's output for a call of a removed static method. */
    private static String removedMerge(String argumentTypes) {
        return explain("""
                [ERROR] /w/App.java:[20,13] cannot find symbol
                [ERROR]   symbol:   method merge(%s)
                [ERROR]   location: class org.opts.OptionsUtils
                """.formatted(argumentTypes));
    }

    @Test
    void missingMethodShowsWhatTheTypesOfItsArgumentsOffer() {
        String out = removedMerge("org.opts.Options,java.lang.Class<org.lib.Greeter>,java.lang.String");
        assertTrue(out.contains("has no member 'merge'"), out);
        // names once, without getters, setters and Object's methods; "issue" is not a getter
        assertTrue(out.contains("org.opts.Options: issue, mutate\n"), out);
        // the type inside Class<...> counts too; JDK types do not
        assertTrue(out.contains("org.lib.Greeter: hello"), out);
        assertFalse(out.contains("java.lang.String:") || out.contains("java.lang.Class:"), out);
        assertTrue(out.contains("Details: jnav lookup \"org.opts.Options\""), out);
    }

    @Test
    void argumentTypesThatAddNothingAreNotMentioned() {
        // nothing but getters, the class of the failing call itself, project code, an ambiguous simple name, a lambda
        String out = removedMerge("org.opts.Plain,org.opts.OptionsUtils,com.app.Own,Client,(x)->x.foo()");
        assertTrue(out.contains("has no member 'merge'"), out);
        assertFalse(out.contains("types in the call"), out);
        assertFalse(removedMerge("").contains("types in the call"), out);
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
    void allProblemsAreParsedSoThatTheOnesLeftOutCanBeCounted() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 10; i++) lines.add("App.java:" + i + ": error: package p" + i + " does not exist");
        assertEquals(10, ExplainError.parse(String.join("\n", lines)).size());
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

    // ---- class names as plain javac and Gradle print them: simple names, generic methods ----

    private static Path appFile(String relative) {
        return base.resolve("ws").resolve("app").resolve(relative);
    }

    @Test
    void genericMethodNamesInNotApplicableLinesAreParsed() {
        List<ExplainError.Problem> ps = ExplainError.parse("""
                Bad.java:14: error: no suitable method found for readValue(int,Class<String>)
                        om.readValue(42, String.class);
                          ^
                    method Mapper.<T#1>readValue(String,Class<T#1>) is not applicable
                      (cannot infer type-variable(s) T#1
                Bad.java:15: error: no suitable method found for readValue(int)
                    method org.json.Mapper.<T>readValue(java.lang.String,java.lang.Class<T>) is not applicable
                Bad.java:16: error: no suitable method found for baseUrl(int)
                    method Builder.baseUrl(String) is not applicable
                """);
        assertEquals(3, ps.size(), ps.toString());
        assertEquals("Mapper", ps.get(0).type());
        assertEquals("readValue", ps.get(0).name());
        assertEquals(2, ps.get(0).argCount());
        assertEquals("org.json.Mapper", ps.get(1).type());
        assertEquals("Builder", ps.get(2).type());
    }

    @Test
    void aPathWithSpacesAtTheStartOfTheLineIsTheWholePath() {
        List<ExplainError.Problem> ps = ExplainError.parse("""
                C:\\Users\\John Smith\\w\\App.java:12: error: cannot find symbol
                  symbol:   method zzz()
                  location: interface Builder
                """);
        assertEquals("C:\\Users\\John Smith\\w\\App.java", ps.get(0).file());
        assertEquals("App.java:12", ps.get(0).where());
    }

    @Test
    void aPrefixBeforeThePathIsNotPartOfIt() {
        List<ExplainError.Problem> ps = ExplainError.parse(
                "2024-01-01T12:00:00.123Z [ERROR] /home/u/app/src/Foo.java:[3,8] package com.x does not exist");
        assertEquals("/home/u/app/src/Foo.java", ps.get(0).file());
    }

    @Test
    void compilerPathsBecomePathsOfThisSystem() {
        assertEquals("C:/x/A.java", ExplainError.osPath("/C:/x/A.java"));
        assertEquals("C:/x/A.java", ExplainError.osPath("file:/C:/x/A.java"));
        assertEquals("C:\\x\\A.java", ExplainError.osPath("C:\\x\\A.java"));
        assertEquals("/home/x/A.java", ExplainError.osPath("/home/x/A.java"));
        assertEquals("/home/x/A.java", ExplainError.osPath("file:///home/x/A.java"));
        assertEquals("src/main/java/A.java", ExplainError.osPath("src/main/java/A.java"));
    }

    @Test
    void wrongArgumentsToAMethodOfASimplyNamedTypeUseTheClassThatHasTheMethod() {
        String out = explain("""
                Bad.java:16: error: method defaultHeaders in interface Builder cannot be applied to given types;
                        b.defaultHeaders("a", "b");
                         ^
                  required: Consumer<String>
                  found:    String,String
                """);
        assertTrue(out.contains("Overloads of org.web.RestClient.Builder.defaultHeaders"), out);
        assertFalse(out.contains("Thread.Builder"), out);
    }

    @Test
    void theOverloadsJavacTriedChooseBetweenClassesWithTheMethod() {
        // both Builders have baseUrl(String); only RestClient.Builder also has baseUrl(URI)
        String out = explain("""
                Bad.java:17: error: no suitable method found for baseUrl(int)
                        b.baseUrl(42);
                         ^
                    method Builder.baseUrl(String) is not applicable
                      (argument mismatch; int cannot be converted to String)
                    method Builder.baseUrl(URI) is not applicable
                      (argument mismatch; int cannot be converted to URI)
                """);
        assertTrue(out.contains("Overloads of org.web.RestClient.Builder.baseUrl"), out);
    }

    @Test
    void theCodeJavacShowsChoosesBetweenClassesWithTheMethod() {
        String out = explain("""
                Bad.java:7: error: no suitable method found for baseUrl(int)
                        WebClient.builder().baseUrl(42);
                                           ^
                    method Builder.baseUrl(String) is not applicable
                      (argument mismatch; int cannot be converted to String)
                """);
        assertTrue(out.contains("Overloads of org.web2.WebClient.Builder.baseUrl"), out);
    }

    @Test
    void noSuitableGenericMethodShowsItsOverloads() {
        String out = explain("""
                Bad.java:14: error: no suitable method found for readValue(int,Class<String>)
                        om.readValue(42, String.class);
                          ^
                    method Mapper.<T#1>readValue(String,Class<T#1>) is not applicable
                      (cannot infer type-variable(s) T#1
                        (argument mismatch; int cannot be converted to String))
                    method Mapper.<T#2>readValue(File,Class<T#2>) is not applicable
                """);
        assertTrue(out.contains("Overloads of org.json.Mapper.readValue"), out);
        assertFalse(out.contains("does not name the class"), out);
    }

    @Test
    void aMissingMemberOfASimplyNamedTypeIsNotReportedAgainstAnArbitraryClass() {
        // no file, no code naming the outer class: RestClient.Builder and WebClient.Builder both have baseUrl
        String out = explain("""
                Bad.java:10: error: cannot find symbol
                                .baseUri("http://x")
                                ^
                  symbol:   method baseUri(String)
                  location: interface Builder
                """);
        assertFalse(out.contains("has no member"), out);
        assertTrue(out.contains("'Builder' matches"), out);
        assertTrue(out.contains("org.web.RestClient.Builder"), out);
        assertTrue(out.contains("org.web2.WebClient.Builder"), out);
        assertFalse(out.contains("java.lang.Thread.Builder"), out);
        assertFalse(out.contains("HttpRequest.Builder"), out); // has uri(): a substring of baseUri, not a similar name
    }

    @Test
    void withoutAnyEvidenceTheAnswerSaysTheNameIsAmbiguous() {
        for (String member : new String[] {"zzz", "buildClient"}) {
            String out = explain("""
                    Bad.java:10: error: cannot find symbol
                            b.%s();
                             ^
                      symbol:   method %s()
                      location: interface Builder
                    """.formatted(member, member));
            assertTrue(out.contains("'Builder' matches"), out);
            assertTrue(out.contains("the error does not say which"), out);
            assertFalse(out.contains("has no member"), out);
            assertFalse(out.contains("Assumed"), out);
            assertFalse(out.contains("; has build"), out); // "build" is in "buildClient": not a similar name
        }
    }

    @Test
    void aMemberWithASimilarNameChoosesTheClass() {
        // only RestClient.Builder has defaultHeaders
        String out = explain("""
                Bad.java:10: error: cannot find symbol
                  symbol:   method defaultHeader(Consumer<String>)
                  location: interface Builder
                """);
        assertTrue(out.contains("Assumed org.web.RestClient.Builder: it has a member similar to 'defaultHeader'"), out);
        assertTrue(out.contains("Similar members:"), out);
        assertTrue(out.contains("defaultHeaders("), out);
    }

    @Test
    void aMethodJavacFoundInAnInternalClassIsNotDenied() {
        String out = explain("""
                Bad.java:16: error: method spin in class Gadget cannot be applied to given types;
                  required: int
                  found:    String
                """);
        assertTrue(out.contains("Overloads of org.x2.impl.Gadget.spin"), out);
        assertFalse(out.contains("has no member"), out);
    }

    @Test
    void wrongConstructorArgumentsUseTheConstructorsJavacTried() {
        String out = explain("""
                Bad.java:16: error: constructor Gadget in class Gadget cannot be applied to given types;
                  required: no arguments
                  found:    int
                """);
        assertTrue(out.contains("Constructors of org.x1.Gadget"), out);
        assertFalse(out.contains("<init>"), out);
    }

    @Test
    void aFileOutsideTheWorkspaceIsNotRead() {
        for (Path file : new Path[] {base.resolve("outside/Outside.java"), base.resolve("ws/app/src/main/java/com/app/Missing.java")}) {
            String out = explain(file + """
                    :7: error: cannot find symbol
                      symbol:   method zzz()
                      location: interface Builder
                    """);
            assertTrue(out.contains("'Builder' matches"), file + "\n" + out);
        }
    }

    @Test
    void theFailingFileFoundByItsAbsolutePathDecides() {
        String out = explain(appFile("src/main/java/com/app/UsesClient.java") + """
                :7: error: cannot find symbol
                  symbol:   method zzz()
                  location: interface Builder
                """);
        assertTrue(out.contains("org.web.RestClient.Builder (org.web:web:1.0 (build: app)) has no member 'zzz'"), out);
        assertTrue(out.contains("Assumed org.web.RestClient.Builder"), out);
    }

    @Test
    void theFailingFileFoundByARelativePathOrItsNameDecides() {
        for (String path : new String[] {"src/main/java/com/app/UsesClient.java", "UsesClient.java"}) {
            String out = explain(path + """
                    :7: error: cannot find symbol
                      symbol:   method zzz()
                      location: interface Builder
                    """);
            assertTrue(out.contains("org.web.RestClient.Builder (org.web:web:1.0 (build: app)) has no member 'zzz'"), path + "\n" + out);
        }
    }

    @Test
    void theFailingFileInMavenFormatDecides() {
        String out = explain(mavenError(appFile("src/main/java/com/app/UsesClient.java"), "cannot find symbol") + """

                [ERROR]   symbol:   method zzz()
                [ERROR]   location: interface Builder
                """);
        assertTrue(out.contains("org.web.RestClient.Builder (org.web:web:1.0 (build: app)) has no member 'zzz'"), out);
    }

    @Test
    void theFailingFileInADirectoryWithASpaceDecides() {
        String out = explain(appFile("extra dir/Spaced.java") + """
                :7: error: cannot find symbol
                  symbol:   method zzz()
                  location: interface Builder
                """);
        assertTrue(out.contains("org.web.RestClient.Builder (org.web:web:1.0 (build: app)) has no member 'zzz'"), out);
    }

    @Test
    void aNestedJdkTypeIsNotChosenBecauseItsOuterClassIsInJavaLang() {
        // java.lang makes Thread visible, not Thread.Builder: a file that never names Thread gives no evidence for it
        String out = explain(appFile("src/main/java/com/app/NoImports.java") + """
                :5: error: cannot find symbol
                  symbol:   method zzz()
                  location: interface Builder
                """);
        assertTrue(out.contains("'Builder' matches"), out);
        assertFalse(out.contains("has no member"), out);
    }

    @Test
    void aFileNameOfTwoProjectFilesIsNoEvidence() {
        String out = explain("""
                Dup.java:3: error: cannot find symbol
                  symbol:   method zzz()
                  location: interface Builder
                """);
        assertTrue(out.contains("'Builder' matches"), out);
        assertFalse(out.contains("has no member"), out);
    }

    @Test
    void aFileNameMatchesOnlyAWholeFileName() {
        // "Client.java" is not "UsesClient.java"
        String out = explain("""
                Client.java:7: error: cannot find symbol
                  symbol:   method zzz()
                  location: interface Builder
                """);
        assertTrue(out.contains("'Builder' matches"), out);
    }

    @Test
    void aFullyQualifiedLocationIsUsedAsItIs() {
        String out = explain("""
                Bad.java:10: error: cannot find symbol
                  symbol:   method zzz()
                  location: interface org.web.RestClient.Builder
                """);
        assertTrue(out.contains("org.web.RestClient.Builder (org.web:web:1.0 (build: app)) has no member 'zzz'"), out);
        assertFalse(out.contains("Assumed"), out);
    }

    @Test
    void aMissingImportOfAProjectClassNamesItsSourceFile() {
        String out = explain("""
                App.java:9: error: cannot find symbol
                  symbol:   class Own
                  location: class com.app.App
                """);
        assertTrue(out.contains("A class of this project (not a library):"), out);
        assertTrue(out.contains("import com.app.Own;"), out);
        assertTrue(out.contains("com.app.Own  ->  app/src/main/java/com/app/Own.java"), out);
        assertTrue(out.contains("check that this module depends on it"), out);
    }

    @Test
    void aMisspelledClassShowsSimilarOnesWithTheirJars() {
        String out = explain("""
                App.java:9: error: cannot find symbol
                  symbol:   class Greetr
                  location: class com.app.App
                """);
        assertTrue(out.contains("No class 'Greetr' on the project's classpath."), out);
        assertTrue(out.lines().anyMatch(l -> l.strip().startsWith("org.lib.Greeter   // org.lib:lib:1.0")), out);
    }

    /** Without the location line a name in capitals is most likely a class whose import is missing. */
    @Test
    void anErrorThatDoesNotNameTheClassSaysWhatIsMissing() {
        String out = explain("App.java:9: error: cannot find symbol\n  symbol:   variable Greeter\n");
        assertTrue(out.contains("import org.lib.Greeter;"), out);
        out = explain("App.java:9: error: cannot find symbol\n  symbol:   method hello(String)\n");
        assertTrue(out.contains("pass the full compiler output with the 'location:' line"), out);
    }

    /** A static call of a class that is not imported: the location is the calling class. */
    @Test
    void aVariableThatIsAClassIsLookedForAsOne() {
        String out = explain("""
                App.java:9: error: cannot find symbol
                  symbol:   variable Greeter
                  location: class com.app.Own
                """);
        assertTrue(out.contains("com.app.Own is a class of this project"), out);
        assertTrue(out.contains("import org.lib.Greeter;"), out);
    }

    /** The path comes from text the agent passed: it must not make jnav read or contact anything outside the workspace. */
    @Test
    void onlyFilesOfTheWorkspaceAreOpened() {
        Path inside = base.resolve("ws/app/src/main/java/com/app/Own.java");
        assertNotNull(ExplainError.sourceFile(ws, inside.toString()));
        List<String> elsewhere = new ArrayList<>(List.of(base.resolve("outside/Outside.java").toString(),
                inside.getParent().resolve("../../../../../../../outside/Outside.java").toString(), "app/../../outside/Outside.java", "bad\0name/X.java"));
        if (Dirs.isWindows()) {
            String p = inside.toAbsolutePath().toString();
            String share = "\\\\localhost\\" + p.charAt(0) + "$" + p.substring(2); // the same file, through the network
            elsewhere.addAll(List.of(share, share.replace('\\', '/')));
        }
        List<Path> roots = List.of(ws.dir().toAbsolutePath().normalize());
        for (String path : elsewhere) {
            assertEquals(java.util.Set.of(), ExplainError.candidates(ws, roots, path), "would be opened: " + path);
            assertNull(ExplainError.sourceFile(ws, path), path);
        }
    }

    @Test
    void theClassThatInheritsTheCalledMethodIsChosen() {
        String out = explain("""
                App.java:9: error: method handle in class Handler cannot be applied to given types;
                  required: String
                  found:    int
                """);
        assertTrue(out.contains("Assumed org.h2.Handler: it is the only class named 'Handler' with a method 'handle'"), out);
        assertTrue(out.contains("Overloads of org.h2.Handler.handle, including inherited ones"), out);
        assertTrue(out.contains("[in org.h2.Base]"), out);
    }
}
