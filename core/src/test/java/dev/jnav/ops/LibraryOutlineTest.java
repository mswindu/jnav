package dev.jnav.ops;

import dev.jnav.TestBuilds;
import dev.jnav.index.ZipsAccess;
import dev.jnav.workspace.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Queries that name a library or a package instead of a class. */
class LibraryOutlineTest {
    @TempDir
    Path dir;
    private Path repo;
    private Path billing;

    @BeforeEach
    void libraries() throws IOException {
        repo = Files.createDirectories(dir.resolve("repo"));
        billing = TestBuilds.jar(repo, "billing-client-2.1", Map.of(
                "com/acme/pay/Invoice.java", "package com.acme.pay; public class Invoice { public static class Line {} }",
                "com/acme/pay/Payments.java", "package com.acme.pay; public interface Payments {}",
                "com/acme/pay/wire/Codec.java", "package com.acme.pay.wire; public class Codec {}",
                "com/acme/pay/wire/package-info.java", "@Deprecated package com.acme.pay.wire;",
                "META-INF/billing/defaults.properties", "timeout=5",
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n",
                "META-INF/maven/com.acme/billing-client/pom.properties", "version=2.1",
                "META-INF/LICENSE.txt", "free"));
    }

    @AfterEach
    void closeJars() {
        ZipsAccess.closeAll();
    }

    private String lookup(Path project, String query) {
        Workspace ws = new Workspace(project, false);
        return Lookup.run(ws.index(Duration.ofSeconds(10)), ws, query, false, Style.MCP);
    }

    private Path billingProject() throws IOException {
        Path project = dir.resolve("project");
        TestBuilds.build(project, TestBuilds.mainDep("com.acme:billing-client:2.1", billing));
        return project;
    }

    @Test
    void aLibraryIsFoundByItsCoordinatesInTheFormsAgentsWrite() throws IOException {
        Path project = billingProject();
        for (String query : List.of("com.acme:billing-client", "com.acme:billing-client:2.1", "com.acme.billing-client",
                "com.acme.billing_client", "billing-client", "billing-client-2.1.jar", "`com.acme:billing-client`")) {
            String out = lookup(project, query);
            assertTrue(out.startsWith("Library com.acme:billing-client:2.1 (build: project)\n"), query + ": " + out);
            assertTrue(out.contains("3 classes (nested ones not counted):\ncom.acme.pay: Invoice, Payments\ncom.acme.pay.wire: Codec\n"), out);
            assertTrue(out.contains("Next: java_lookup(\"com.acme.pay.Invoice\")"), out);
        }
    }

    @Test
    void resourcesOfALibraryAreNamedWithoutTheUsualOnes() throws IOException {
        String out = lookup(billingProject(), "billing-client");
        assertTrue(out.contains("Resources: META-INF/billing/defaults.properties (read with java_source(\"META-INF/billing/defaults.properties\"))\n"), out);
        assertTrue(out.contains("Code: no sources, classes are decompiled on request\n"), out);
        assertFalse(out.contains("MANIFEST") || out.contains("pom.properties") || out.contains("LICENSE"), out);
    }

    @Test
    void anotherVersionThanTheProjectUsesIsCorrected() throws IOException {
        String out = lookup(billingProject(), "com.acme:billing-client:1.9");
        assertTrue(out.startsWith("The project uses version 2.1 of this library, not 1.9.\nLibrary com.acme:billing-client:2.1"), out);
    }

    @Test
    void aPackageListsItsClassesAndThePackagesBelow() throws IOException {
        Path project = billingProject();
        for (String query : List.of("com.acme.pay", "com.acme.pay.*", "com.acme.pay.**", "com/acme/pay", "com.acme.pay.")) {
            String out = lookup(project, query);
            assertTrue(out.startsWith("Package com.acme.pay\nFrom: com.acme:billing-client:2.1 (build: project)\n"), query + ": " + out);
            assertTrue(out.contains("com.acme.pay: Invoice, Payments\ncom.acme.pay.wire: Codec\n"), out);
        }
        // a part of the name that has no classes of its own
        assertTrue(lookup(project, "com.acme").contains("com.acme.pay: Invoice, Payments\n"));
        assertTrue(lookup(project, "java.util.function").contains("BiFunction, "), "JDK package");
    }

    /** Agents ask java_source about a library too. */
    @Test
    void sourceOfALibraryOrAPackageListsItsClasses() throws IOException {
        Workspace ws = new Workspace(billingProject(), false);
        for (String name : List.of("com.acme.billing-client", "com.acme:billing-client:2.1", "billing-client", "com.acme.pay", "com/acme/pay")) {
            String out = SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, name, null, null, null, null, Style.MCP);
            assertTrue(out.contains("com.acme.pay: Invoice, Payments\n"), name + ": " + out);
        }
        String code = SourceOp.run(ws.index(Duration.ofSeconds(10)), ws, "invoice", null, null, null, null, Style.MCP);
        assertTrue(code.startsWith("com/acme/pay/Invoice.java"), code);
    }

    @Test
    void aLargeLibraryIsListedByPackages() throws IOException {
        Map<String, String> files = new HashMap<>();
        for (int p = 0; p < 20; p++) {
            for (int c = 0; c < 30; c++) {
                files.put("org/big/p" + p + "/SomeRatherLongName" + c + ".java", "package org.big.p" + p + "; class SomeRatherLongName" + c + " {}");
            }
        }
        Path project = dir.resolve("big");
        TestBuilds.build(project, TestBuilds.mainDep("org.big:big-lib:1", TestBuilds.jar(repo, "big-lib-1", files)));

        String library = lookup(project, "org.big:big-lib");
        assertTrue(library.contains("600 classes (nested ones not counted) in 20 packages:\n"), library);
        assertTrue(library.contains("org.big.p7 (30 classes)\n"), library);
        assertFalse(library.contains("SomeRatherLongName"), library);
        assertTrue(library.contains("Next: java_lookup(\"org.big.p0\") lists the classes of a package."), library);
        assertTrue(lookup(project, "org.big.p7").contains("org.big.p7: SomeRatherLongName0, "), lookup(project, "org.big.p7"));
    }

    @Test
    void aLibraryWithoutClassesSaysSo() throws IOException {
        Path project = dir.resolve("starter");
        TestBuilds.build(project, TestBuilds.mainDep("org.boot:web-starter:3", TestBuilds.jar(repo, "web-starter-3", Map.of("META-INF/x.txt", "x"))));
        String out = lookup(project, "web-starter");
        assertTrue(out.contains("It has no classes: such a library only brings other dependencies."), out);
    }

    @Test
    void theSameArtifactOfTwoGroupsAsksForTheGroup() throws IOException {
        Path other = TestBuilds.jar(repo, "other", Map.of("net/other/Thing.java", "package net.other; public class Thing {}"));
        Path project = dir.resolve("two");
        TestBuilds.build(project, TestBuilds.mainDep("com.acme:billing-client:2.1", billing), TestBuilds.mainDep("net.other:billing-client:7", other));
        String out = lookup(project, "billing-client");
        assertTrue(out.startsWith("2 libraries are named 'billing-client'."), out);
        assertTrue(out.contains("- com.acme:billing-client:2.1 (build: two)") && out.contains("- net.other:billing-client:7 (build: two)"), out);
        String one = lookup(project, "net.other:billing-client");
        assertTrue(one.contains("net.other: Thing"), one);
    }

    @Test
    void twoVersionsInOneWorkspaceAreBothNamed() throws IOException {
        Path newer = TestBuilds.jar(repo, "billing-client-3.0", Map.of("com/acme/pay/Refund.java", "package com.acme.pay; public class Refund {}"));
        TestBuilds.build(dir.resolve("ws/one"), TestBuilds.mainDep("com.acme:billing-client:2.1", billing));
        TestBuilds.build(dir.resolve("ws/two"), TestBuilds.mainDep("com.acme:billing-client:3.0", newer));
        String out = lookup(dir.resolve("ws"), "com.acme:billing-client");
        assertTrue(out.contains("Other versions in this workspace: com.acme:billing-client:3.0 (build: two)"), out);
        String exact = lookup(dir.resolve("ws"), "com.acme:billing-client:3.0");
        assertTrue(exact.startsWith("Library com.acme:billing-client:3.0 (build: two)\n") && exact.contains("com.acme.pay: Refund\n"), exact);
    }

    /** Ignoring case, "io.acme" reads as a member of the JDK class java.lang.IO, and "net.acme" of sun.nio.ch.Net. */
    @Test
    void aPackageIsNotTakenForAMemberOfAClassInAnotherCase() throws IOException {
        Path jar = TestBuilds.jar(repo, "wire-1", Map.of("net/acme/Wire.java", "package net.acme; public class Wire {}",
                "org/x/Net.java", "package org.x; public class Net { public int port; }"));
        Path project = dir.resolve("net");
        TestBuilds.build(project, TestBuilds.mainDep("net.acme:wire:1", jar));
        assertTrue(lookup(project, "net.acme").startsWith("Package net.acme\n"), lookup(project, "net.acme"));
        assertTrue(lookup(project, "net.acme:wire").startsWith("Library net.acme:wire:1 "), lookup(project, "net.acme:wire"));
        // still a member in another case where no such package exists
        assertTrue(lookup(project, "org.x.net.port").startsWith("Field org.x.Net.port"), lookup(project, "org.x.net.port"));
    }

    @Test
    void aClassWinsOverAPackageAndALibrary() throws IOException {
        Path jar = TestBuilds.jar(repo, "invoice-1", Map.of("com/x/Other.java", "package com.x; public class Other {}"));
        Path project = dir.resolve("same-name");
        TestBuilds.build(project, TestBuilds.mainDep("com.acme:billing-client:2.1", billing), TestBuilds.mainDep("com.x:invoice:1", jar));
        assertTrue(lookup(project, "invoice").startsWith("public class Invoice"), lookup(project, "invoice"));
        assertTrue(lookup(project, "com.x:invoice").startsWith("Library com.x:invoice:1"), lookup(project, "com.x:invoice"));
    }

    @Test
    void unknownCoordinatesAreNotADependency() throws IOException {
        String out = lookup(billingProject(), "com.acme:billing-server:2.1");
        assertTrue(out.startsWith("No library 'com.acme:billing-server:2.1' among the dependencies of this project (jars searched: 1)."), out);
        assertTrue(out.contains("Similar: com.acme:billing-client:2.1"), out);
        assertFalse(out.contains("No class at all in package"), out);
    }

    @Test
    void unknownCoordinatesInAnIncompleteBuildMayBeMissing() throws IOException {
        Path project = dir.resolve("unresolved");
        TestBuilds.settingsGradle(project, "");
        String out = lookup(project, "com.acme:billing-client:2.1");
        assertTrue(out.contains("No library 'com.acme:billing-client:2.1' among the dependencies resolved so far"), out);
        assertTrue(out.contains("results may be incomplete"), out);
    }

    private Path copyOfBilling(Path jar) throws IOException {
        Files.createDirectories(jar.getParent());
        return Files.copy(billing, jar);
    }

    @Test
    void aJarNamedByFileIsFoundByItsPathAndItsName() throws IOException {
        Path project = dir.resolve("project");
        TestBuilds.build(project, TestBuilds.localJar("libs/acme.jar", copyOfBilling(project.resolve("libs/acme.jar"))));
        for (String query : List.of("libs/acme.jar", "acme.jar", "acme")) {
            String out = lookup(project, query);
            assertTrue(out.startsWith("Library libs/acme.jar (build: project)\n"), query + ": " + out);
            assertTrue(out.contains("com.acme.pay: Invoice, Payments\n"), query + ": " + out);
        }
    }

    @Test
    void jarsOfOneNameAreNotVersionsOfOneLibrary() throws IOException {
        Path project = dir.resolve("project");
        TestBuilds.build(project, TestBuilds.localJar("a/libs/acme.jar", copyOfBilling(project.resolve("a/libs/acme.jar"))),
                TestBuilds.localJar("b/libs/acme.jar", copyOfBilling(project.resolve("b/libs/acme.jar"))));
        String out = lookup(project, "acme");
        assertTrue(out.startsWith("2 libraries are named 'acme'."), out);
        assertTrue(out.contains("- a/libs/acme.jar (build: project)\n- b/libs/acme.jar (build: project)\n"), out);
        assertTrue(out.contains("Example: java_lookup(\"a/libs/acme.jar\")\n"), out);
        assertTrue(lookup(project, "b/libs/acme.jar").startsWith("Library b/libs/acme.jar (build: project)\n"));
    }

    @Test
    void jarsOfOnePathInTwoBuildsAreTwoLibraries() throws IOException {
        Path work = dir.resolve("work");
        for (String name : List.of("one", "two")) {
            Path jar = copyOfBilling(work.resolve(name).resolve("libs/acme.jar"));
            TestBuilds.build(work.resolve(name), TestBuilds.localJar("libs/acme.jar", jar));
        }
        String out = lookup(work, "acme");
        assertFalse(out.contains("Other versions"), out);
        assertTrue(out.contains("- libs/acme.jar (build: one)\n- libs/acme.jar (build: two)\n"), out);
        assertTrue(out.contains("project_dir"), out);
    }

    /** Its own classes first, cut with the number left; the packages below it only counted. */
    @Test
    void aLargePackageListsItsOwnClassesAndCountsThoseBelow() throws IOException {
        Map<String, String> files = new HashMap<>();
        for (int c = 100; c < 400; c++) files.put("org/wide/SomeRatherLongName" + c + ".java", "package org.wide; class SomeRatherLongName" + c + " {}");
        for (int p = 100; p < 200; p++) files.put("org/wide/p" + p + "/One.java", "package org.wide.p" + p + "; class One {}");
        Path project = dir.resolve("wide");
        TestBuilds.build(project, TestBuilds.mainDep("org.wide:wide-lib:1", TestBuilds.jar(repo, "wide-lib-1", files)));

        String out = lookup(project, "org.wide");
        assertTrue(out.contains("400 classes (nested ones not counted) in 101 packages:\norg.wide: SomeRatherLongName100, "), out);
        Matcher more = Pattern.compile("^org\\.wide: (.*), \\.\\.\\. (\\d+) more$", Pattern.MULTILINE).matcher(out);
        assertTrue(more.find(), out);
        assertEquals(300, more.group(1).split(", ").length + Integer.parseInt(more.group(2)), out);
        assertTrue(out.contains("org.wide.p179 (1 class)\n... and 20 more packages\n"), out);
        assertTrue(out.contains("Next: java_lookup(\"org.wide.SomeRatherLongName100\") shows a class.\n"), out);
    }

    @Test
    void manyResourcesAreCounted() throws IOException {
        Map<String, String> files = new HashMap<>(Map.of("org/res/A.java", "package org.res; public class A {}"));
        for (int i = 10; i < 22; i++) files.put("conf/r" + i + ".properties", "x");
        Path project = dir.resolve("res");
        TestBuilds.build(project, TestBuilds.mainDep("org.res:res-lib:1", TestBuilds.jarWithSources(repo, "res-lib-1", files)));
        String out = lookup(project, "res-lib");
        assertTrue(out.contains("conf/r17.properties, ... 4 more"), out);
        assertFalse(out.contains("r18"), out);
        assertTrue(out.contains("Code: source available (sources.jar)\n"), out);
    }
}
