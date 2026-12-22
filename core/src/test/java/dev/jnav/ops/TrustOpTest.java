package dev.jnav.ops;

import dev.jnav.config.Trust;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code jnav trust} and {@code jnav untrust}: which directories end up in the trusted list. No build is run. */
class TrustOpTest {
    @TempDir
    Path dir;

    /** The trusted list is one file for the whole test run. */
    @AfterEach
    void removeOwnEntries() throws IOException {
        Path own = dir.toRealPath();
        for (Path p : Trust.list()) {
            if (p.startsWith(own)) Trust.remove(p);
        }
    }

    private Path gradleBuild(String name) throws IOException {
        Path d = Files.createDirectories(dir.resolve(name));
        Files.writeString(d.resolve("settings.gradle"), "");
        return d;
    }

    /** {@code shop/module-a}, a module of the build {@code shop}. */
    private Path mavenModule() throws IOException {
        Path shop = mavenBuild(dir.resolve("shop"));
        Files.writeString(shop.resolve("pom.xml"), "<project><modules><module>module-a</module></modules></project>");
        return mavenBuild(shop.resolve("module-a"));
    }

    private static Path mavenBuild(Path d) throws IOException {
        Files.createDirectories(d);
        Files.writeString(d.resolve("pom.xml"), "<project/>");
        return d;
    }

    @Test
    void aSubmoduleTrustsTheRootOfItsBuild() throws IOException {
        Path module = mavenModule();
        Path shop = module.getParent();

        TrustOp.Answer a = TrustOp.trust(module, TrustOp.Scope.BUILDS, false);

        assertEquals(0, a.exitCode(), a.text());
        assertTrue(Trust.isTrusted(shop), a.text());
        assertTrue(a.text().contains("Trusted: " + shop.toRealPath()), a.text());
    }

    /** Trusting it must not allow the build around it, which the user did not name. */
    @Test
    void aBuildInsideAnotherIsTrustedAlone() throws IOException {
        Path sample = mavenBuild(mavenModule().resolveSibling("sample"));

        TrustOp.Answer a = TrustOp.trust(sample, TrustOp.Scope.BUILDS, false);

        assertTrue(Trust.isTrusted(sample), a.text());
        assertFalse(Trust.isTrusted(sample.getParent()), a.text());
    }

    @Test
    void aFolderOfProjectsTrustsEachBuildFoundNow() throws IOException {
        Path one = gradleBuild("work/one");
        Path two = mavenBuild(dir.resolve("work/two"));
        Path work = dir.resolve("work");

        TrustOp.Answer a = TrustOp.trust(work, TrustOp.Scope.BUILDS, false);

        assertEquals(0, a.exitCode(), a.text());
        assertTrue(Trust.isTrusted(one));
        assertTrue(Trust.isTrusted(two));
        assertFalse(Trust.isTrusted(gradleBuild("work/cloned-later")));
        assertTrue(a.text().contains("--folder"), a.text()); // how to cover the builds that come later
    }

    @Test
    void theFolderScopeCoversBuildsThatComeLater() throws IOException {
        gradleBuild("work/one");
        TrustOp.trust(dir.resolve("work"), TrustOp.Scope.FOLDER, false);
        assertTrue(Trust.isTrusted(gradleBuild("work/cloned-later")));
        assertFalse(Trust.isTrusted(dir));
    }

    @Test
    void aFolderWithoutBuildsIsTrustedOnlyAsAFolder() throws IOException {
        Path empty = Files.createDirectories(dir.resolve("empty"));
        TrustOp.Answer a = TrustOp.trust(empty, TrustOp.Scope.BUILDS, false);
        assertEquals(1, a.exitCode());
        assertFalse(Trust.isTrusted(empty));
        assertTrue(a.text().contains("No Gradle or Maven build") && a.text().contains("--folder"), a.text());

        assertEquals(0, TrustOp.trust(empty, TrustOp.Scope.FOLDER, false).exitCode());
        assertTrue(Trust.isTrusted(empty));
    }

    @Test
    void aFolderThatHoldsEverythingIsRefused() throws IOException {
        Path temp = Path.of(System.getProperty("java.io.tmpdir"));
        TrustOp.Answer a = TrustOp.trust(temp, TrustOp.Scope.FOLDER, false);
        assertEquals(1, a.exitCode());
        assertTrue(a.text().contains("--force"), a.text());
        assertFalse(Trust.isTrusted(temp));
    }

    @Test
    void untrustUndoesTrustOfTheSameDirectory() throws IOException {
        Path one = gradleBuild("work/one");
        Path module = mavenModule();
        Path shop = module.getParent();
        TrustOp.trust(dir.resolve("work"), TrustOp.Scope.BUILDS, false);
        TrustOp.trust(module, TrustOp.Scope.BUILDS, false);

        assertTrue(TrustOp.untrust(dir.resolve("work")).contains("Removed: " + one.toRealPath()));
        assertFalse(Trust.isTrusted(one));
        assertTrue(Trust.isTrusted(shop));
        TrustOp.untrust(module);
        assertFalse(Trust.isTrusted(shop));
        assertTrue(TrustOp.untrust(module).contains("Not in the list"));
    }

    @Test
    void untrustRemovesOnlyTheFolderItselfFirst() throws IOException {
        Path one = gradleBuild("work/one");
        Path work = dir.resolve("work");
        TrustOp.trust(one, TrustOp.Scope.BUILDS, false);
        TrustOp.trust(work, TrustOp.Scope.FOLDER, false);

        String text = TrustOp.untrust(work);
        assertTrue(text.contains("Still trusted below it") && text.contains(one.toRealPath().toString()), text);
        assertFalse(Trust.isTrusted(work));
        assertTrue(Trust.isTrusted(one));

        TrustOp.untrust(work);
        assertFalse(Trust.isTrusted(one));
    }

    @Test
    void untrustOfAnotherDirectoryInABuildKeepsTheBuild() throws IOException {
        Path shop = mavenBuild(dir.resolve("shop"));
        mavenBuild(shop.resolve("samples/hello")); // samples has builds of its own: trust would take those
        TrustOp.trust(shop, TrustOp.Scope.BUILDS, false);

        assertTrue(TrustOp.untrust(shop.resolve("samples")).contains("Not in the list"));
        assertTrue(TrustOp.untrust(shop.resolve("no-such-dir")).contains("Not in the list"));
        assertTrue(Trust.isTrusted(shop));
    }

    @Test
    void theFolderScopeInAModuleTrustsItsBuild() throws IOException {
        Path module = mavenModule();
        Path shop = module.getParent();
        TrustOp.Answer a = TrustOp.trust(module, TrustOp.Scope.FOLDER, false);
        assertTrue(Trust.isTrusted(shop), a.text());
    }

    /** The second is a module of the build above, so the entry of the folder alone would not allow its Gradle run. */
    @Test
    void theFolderScopeCoversTheBuildAboveOfAModuleInIt() throws IOException {
        Path shop = Files.createDirectories(dir.resolve("shop"));
        Files.writeString(shop.resolve("settings.gradle"), "include 'samples:two'");
        Path one = gradleBuild("shop/samples/one");
        Files.writeString(Files.createDirectories(shop.resolve("samples/two")).resolve("build.gradle"), "");

        TrustOp.Answer a = TrustOp.trust(shop.resolve("samples"), TrustOp.Scope.FOLDER, false);

        assertTrue(Trust.isTrusted(one), a.text());
        assertTrue(Trust.isTrusted(gradleBuild("shop/samples/later")), a.text());
        assertTrue(Trust.isTrusted(shop), a.text());
        assertTrue(a.text().contains("Trusted: " + shop.toRealPath() + "\n"), a.text());
    }

    @Test
    void untrustSaysWhenAParentStillCoversTheDirectory() throws IOException {
        Path one = gradleBuild("work/one");
        TrustOp.trust(one, TrustOp.Scope.BUILDS, false);
        TrustOp.trust(dir.resolve("work"), TrustOp.Scope.FOLDER, false);

        String text = TrustOp.untrust(one);

        assertTrue(Trust.isTrusted(one));
        assertTrue(text.contains("still trusted through " + dir.resolve("work").toRealPath()), text);
    }
}
