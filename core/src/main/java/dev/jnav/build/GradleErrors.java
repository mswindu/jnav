package dev.jnav.build;

import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Turns typical Gradle failures (closed networks, proxies, certificates, a missing toolchain JDK) into one actionable
 * sentence, as {@link MavenErrors} does for Maven.
 */
final class GradleErrors {
    private static final Pattern TOOLCHAIN_MISSING = Pattern.compile(
            "no (compatible|matching) toolchains? (found|could be found)|no locally installed toolchains match"
                    + "|cannot find a java installation|unable to download toolchain");
    /** The wrapper's own failure: it ends before Gradle starts, with a stack trace of its main thread. */
    private static final Pattern WRAPPER_FAILED = Pattern.compile(
            "exception in thread \"?main\"?.*(downloading from|unknownhost|timeout|timed out|proxy|connect|pkix|http response code"
                    + "|/distributions/|filenotfoundexception: https?:)", Pattern.DOTALL);

    private GradleErrors() {}

    /** The project's toolchain asks for a JDK that is not installed and could not be downloaded (Gradle 7 to 9 texts). */
    static boolean toolchainMissing(String text) {
        return TOOLCHAIN_MISSING.matcher(text.toLowerCase(Locale.ROOT)).find();
    }

    /** A hint for the user, or null if the output shows nothing we recognise. */
    static String hint(String output, Path root) {
        String o = output.toLowerCase(Locale.ROOT);
        String proxy = "a proxy goes into gradle.properties in the user's .gradle directory (systemProp.https.proxyHost, "
                + "systemProp.https.proxyPort)";
        if (WRAPPER_FAILED.matcher(o).find()) {
            return "the Gradle wrapper could not download Gradle (network, VPN or proxy). Ask the user to run the project's gradlew once "
                    + "in a terminal in " + root + " with network access; " + proxy + "; a corporate mirror goes into distributionUrl "
                    + "in gradle/wrapper/gradle-wrapper.properties";
        }
        if (o.contains("pkix path building failed") || o.contains("unable to find valid certification path")) {
            return "Gradle does not trust the repository's TLS certificate (corporate CA?). The JDK Gradle runs on needs it in its cacerts, "
                    + "or set systemProp.javax.net.ssl.trustStore in gradle.properties in the user's .gradle directory";
        }
        if (o.contains("status code 407") || o.contains("proxy authentication required")) {
            return "the proxy refused access (407): " + proxy + ", with systemProp.https.proxyUser and proxyPassword";
        }
        if (o.contains("status code 401") || o.contains("status code 403")) {
            return "the repository refused access (401/403): its credentials are missing or wrong. They usually come from gradle.properties "
                    + "in the user's .gradle directory or from environment variables, which an agent started from the GUI may not have";
        }
        if (MavenErrors.network(output) || o.contains("could not get 'http") || o.contains("could not head 'http")) {
            return "Gradle could not reach a repository (network, VPN or proxy); " + proxy;
        }
        if (toolchainMissing(output)) {
            return "the JDK the project asks for (toolchain) is not installed and Gradle could not download it. Ask the user to install that "
                    + "JDK";
        }
        return null;
    }
}
