package dev.jnav.build;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the user is told when Gradle fails in a closed network, behind a proxy or without the toolchain's JDK. */
class GradleErrorsTest {
    private static final Path ROOT = Path.of("app");

    private static String hint(String output) {
        return GradleErrors.hint(output, ROOT);
    }

    @Test
    void theWrapperCannotDownloadGradle() {
        for (String cause : List.of(
                "Exception in thread \"main\" java.io.IOException: Downloading from "
                        + "https://services.gradle.org/distributions/gradle-9.9.3-bin.zip failed: timeout (10000ms)",
                "Downloading https://services.gradle.org/distributions/gradle-8.5-bin.zip\n\n"
                        + "Exception in thread \"main\" java.net.UnknownHostException: services.gradle.org",
                "Downloading https://services.gradle.org/distributions/gradle-8.5-bin.zip\n"
                        + "Exception in thread \"main\" java.io.IOException: Unable to tunnel through proxy. Proxy returns \"HTTP/1.1 407\"")) {
            String h = hint(cause);
            assertNotNull(h, cause);
            assertTrue(h.contains("wrapper could not download Gradle"), h);
            assertTrue(h.contains("gradle.properties") && h.contains("distributionUrl"), h);
        }
    }

    @Test
    void aSuccessfulWrapperDownloadIsNotTheReason() {
        String h = hint("Downloading https://services.gradle.org/distributions/gradle-8.5-bin.zip\n...100%\n"
                + "Could not resolve org.x:y:1. <- Could not GET 'https://repo.corp/y-1.pom'. <- Connect to repo.corp failed: Connection refused");
        assertNotNull(h);
        assertFalse(h.contains("wrapper could not download"), h);
        assertTrue(h.contains("could not reach a repository"), h);
    }

    @Test
    void repositoriesRefuseOrAreNotTrusted() {
        assertTrue(hint("Could not GET 'https://repo.corp/y-1.pom'. Received status code 401 from server: Unauthorized")
                .contains("refused access"));
        assertTrue(hint("Could not HEAD 'https://repo.corp/y-1.pom'. Received status code 403 from server: Forbidden")
                .contains("refused access"));
        assertTrue(hint("PKIX path building failed: unable to find valid certification path to requested target")
                .contains("certificate"));
        assertTrue(hint("Could not GET 'https://repo.corp/y-1.pom'. Received status code 407 from server: Proxy Authentication Required")
                .contains("proxy"));
    }

    @Test
    void theToolchainJdkIsMissing() {
        for (String text : List.of(
                // Gradle 7, 8.0-8.7, 8.8+
                "No compatible toolchains found for request specification: {languageVersion=17, vendor=any} (auto-detect true, auto-download true).",
                "No matching toolchains found for requested specification: {languageVersion=17, vendor=any} for WINDOWS on x86_64.",
                "No locally installed toolchains match and toolchain download repositories have not been configured.",
                "Cannot find a Java installation on your machine (Windows 11 10.0 amd64) matching: {languageVersion=17}. "
                        + "Toolchain download repositories have not been configured.",
                "Unable to download toolchain matching the requirements ({languageVersion=17}) from 'https://api.foojay.io/x'")) {
            assertTrue(GradleErrors.toolchainMissing(text), text);
            assertTrue(hint(text).contains("JDK the project asks for"), hint(text));
        }
        assertFalse(GradleErrors.toolchainMissing("Could not resolve org.x:toolchains:1."));
    }

    @Test
    void anErrorInTheBuildScriptGetsNoHint() {
        assertNull(hint("Build file 'build.gradle' line: 3\n* What went wrong:\nCould not find method foo() for arguments [1]"));
        assertNull(hint(""));
    }
}
