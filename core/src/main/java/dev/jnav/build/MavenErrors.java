package dev.jnav.build;

import dev.jnav.util.Proc;
import dev.jnav.util.Text;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns typical Maven failures (closed networks, corporate mirrors, certificates, credentials) into one
 * actionable sentence. The text reaches the agent inside "results may be incomplete", so it names
 * what the user has to do.
 */
final class MavenErrors {
    private static final Pattern USERINFO = Pattern.compile("(://)[^/\\s@]+@");

    private MavenErrors() {}

    /**
     * A hint for the user, or null if the output shows nothing we recognise. A {@code ${env.X}} that the
     * settings use but nobody sets comes first (it explains 401s and unreachable mirrors), followed by what
     * the output itself shows, since the variable may be unrelated (e.g. only for deployment).
     */
    static String hint(String output, MavenSetup setup) {
        if (output == null || output.isBlank()) return null;
        String classified = classify(output, setup);
        String o = output.toLowerCase(Locale.ROOT);
        Map<String, List<String>> missing = setup.missingEnv();
        if (missing.isEmpty() || o.contains("the specified user settings file does not exist")) return classified;
        Map.Entry<String, List<String>> e = missing.entrySet().iterator().next();
        String names = String.join(", ", e.getValue().stream().map(n -> "${env." + n + "}").toList());
        String env = e.getKey() + " uses " + names + ", which is not set for the Maven jnav starts (an agent started from the GUI "
                + "does not get variables from a shell profile). Ask the user to set it " + MavenSetup.whereToSetEnv()
                + ", or to run: jnav maven \"" + setup.root + "\" --env " + e.getValue().get(0) + "=<value>";
        if (classified == null) return env;
        // The variable explains access and connection failures (credentials, mirror URL); for anything else the
        // output's own reason comes first and the variable is only mentioned.
        boolean related = network(output) || o.contains("status code: 401") || o.contains("status code: 403")
                || o.contains("unauthorized") || o.contains("forbidden") || o.contains("could not transfer")
                || o.contains("failed to read artifact descriptor") || o.contains("non-resolvable");
        return related ? env + ". Maven also reports: " + classified : classified + ". Also: " + env;
    }

    private static String classify(String output, MavenSetup setup) {
        String o = output.toLowerCase(Locale.ROOT);
        String root = setup.root.toString();
        MavenSetup.Value s = setup.settings();
        String used = "settings.xml used: " + s.value() + " (" + s.source() + ")";
        String fix = "If the project is built with another settings.xml, ask the user to run: jnav maven \"" + root
                + "\" --settings <path to settings.xml>";
        if (o.contains("the specified user settings file does not exist") || o.contains("the specified global settings file does not exist")) {
            return "the settings.xml Maven was given does not exist (" + s.value() + ", from " + s.source() + "). Ask the user to fix "
                    + "the path or to run: jnav maven \"" + root + "\" --settings <path to settings.xml>";
        }
        if (o.contains("pkix path building failed") || o.contains("unable to find valid certification path")) {
            return "Maven does not trust the repository's TLS certificate (corporate CA?). The JDK Maven runs on needs it in its "
                    + "cacerts, or ask the user to run: jnav maven \"" + root
                    + "\" --arg -Djavax.net.ssl.trustStore=<truststore> (and -Djavax.net.ssl.trustStorePassword=...)";
        }
        if (o.contains("status code: 401") || o.contains("status code: 403") || o.contains(" 401 unauthorized")
                || o.contains(" 403 forbidden") || o.contains("not authorized")) {
            return "the repository refused access (401/403): credentials (<servers> in settings.xml) are missing or wrong. "
                    + used + ". " + fix;
        }
        boolean central = o.contains("repo.maven.apache.org") || o.contains("repo1.maven.org");
        if (network(output)) {
            return central
                    ? "Maven could not reach Maven Central (repo.maven.apache.org). Either the network/VPN/proxy is down, or the "
                      + "project needs a corporate repository (mirror) from its own settings.xml. " + used + ". " + fix
                    : "Maven could not reach a repository (network, VPN or proxy). " + used + ". " + fix;
        }
        if (o.contains("in offline mode")) {
            return "Maven runs offline and some artifacts have not been downloaded yet. Offline mode comes from -o (in jnav "
                    + "maven --arg, .mvn/maven.config or MAVEN_ARGS) or <offline>true</offline> in settings.xml. Ask the user "
                    + "to turn it off, or to download the artifacts once with network access: mvn dependency:resolve in " + root;
        }
        if (o.contains("non-resolvable parent pom") || o.contains("non-resolvable import pom")) {
            return "a parent or BOM POM could not be downloaded, so the build cannot be read. " + used + ". " + fix;
        }
        if (o.contains("could not transfer artifact") || o.contains("could not find artifact") || cachedFailure(output)
                || o.contains("was not found in") || o.contains("failed to read artifact descriptor")) {
            return "some artifacts are not available from the repositories Maven used"
                    + (central ? " (Maven Central). If they come from a corporate repository, its settings.xml is missing" : "")
                    + ". " + used + ". " + fix;
        }
        return null;
    }

    /**
     * Maven remembers a failed download in the local repository and does not try again until the repository's update
     * interval (a day by default) has passed: "... was cached in the local repository, resolution will not be
     * reattempted until ...". A plain retry then fails the same way even when the repository is back.
     */
    static boolean cachedFailure(String output) {
        // Maven 3.0-3.8: "... was cached in the local repository, resolution will not be reattempted ...";
        // 3.9 and 4: "... This failure was cached in the local repository and resolution is not reattempted ..."
        return output != null && output.toLowerCase(Locale.ROOT).contains("was cached in the local repository");
    }

    /**
     * Arguments that make a retry with {@code -U} pointless: updates already forced, no network ({@code -o}), or
     * {@code -nsu}, which wins over {@code -U}.
     */
    static boolean updatesForcedOrImpossible(List<String> args) {
        for (String a : args) {
            if (a.equals("-U") || a.equals("--update-snapshots") || a.equals("-o") || a.equals("--offline")
                    || a.equals("-nsu") || a.equals("--no-snapshot-updates")) return true;
        }
        return false;
    }

    private static final Pattern COORDS = Pattern.compile("([\\w.\\-]+):([\\w.\\-]+):[\\w\\-]+(?::[\\w.\\-]+){1,2}");
    /** Not the failure's subject: the project the error is reported for, the plugin goal that ran. */
    private static final Pattern FOR_PROJECT = Pattern.compile("(?:for|on) project \\S+|goal \\S+");

    /** artifactIds that the lines about remembered failures name (not the project the error is reported for). */
    static Set<String> cachedFailureArtifacts(String output) {
        Set<String> out = new TreeSet<>();
        if (output == null) return out;
        for (String line : output.split("\\R")) {
            if (!cachedFailure(line)) continue;
            Matcher m = COORDS.matcher(FOR_PROJECT.matcher(line).replaceAll(""));
            while (m.find()) out.add(m.group(1) + ":" + m.group(2));
        }
        return out;
    }

    /** A repository could not be reached at all (as opposed to an artifact missing there). */
    static boolean network(String output) {
        if (output == null) return false;
        String o = output.toLowerCase(Locale.ROOT);
        return o.contains("unknownhostexception") || o.contains("unknown host") || o.contains("connect timed out")
                || o.contains("connection refused") || o.contains("no route to host") || o.contains("read timed out")
                || o.contains("connection timed out") || o.contains("network is unreachable");
    }

    /** Maven itself did not start: wrapper download failed, no JDK, command not found. */
    static boolean notStarted(Proc.Result r) {
        if (r.ok() || r.timedOut()) return false;
        String o = r.output();
        // Once Maven runs, a failure always prints [ERROR] lines (also with -q).
        return !o.contains("[ERROR]");
    }

    /** maven-dependency-plugin in this version cannot be used (not in the repositories, needs a newer Maven). */
    static boolean pluginUnavailable(String output) {
        if (output == null) return false;
        for (String line : output.split("\\R")) {
            String l = line.toLowerCase(Locale.ROOT);
            // The plugin itself must be the subject: "Plugin ...:maven-dependency-plugin:X or one of its dependencies
            // could not be resolved", "The plugin ... requires Maven version"; not a project's dependency failure
            // reported by the plugin's goal.
            if (!l.contains("plugin org.apache.maven.plugins:maven-dependency-plugin") && !l.contains("prefix 'dependency'")
                    && !l.contains("plugin 'org.apache.maven.plugins:maven-dependency-plugin")) continue;
            if (l.contains("could not resolve dependencies for project")) continue;
            if (l.contains("could not be resolved") || l.contains("requires maven version") || l.contains("error resolving version")
                    || l.contains("no plugin found") || l.contains("plugin not found") || l.contains("unable to load the mojo")
                    || l.contains("failed to read artifact descriptor") || l.contains("could not find goal")) {
                return true;
            }
        }
        return false;
    }

    /** Short text of the first errors, for the status report. */
    static String summary(String output, int max) {
        if (output == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : output.split("\\R")) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("[INFO]") || t.startsWith("[WARNING]") || t.startsWith("WARNING:")) continue;
            if (t.startsWith("[ERROR] -> [Help") || t.startsWith("[ERROR] For more information") || t.startsWith("[ERROR] Re-run")
                    || t.equals("[ERROR]") || t.startsWith("[ERROR] To see the full") || t.startsWith("[ERROR] [Help")) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(t);
            if (sb.length() > max) break;
        }
        return Text.oneLine(withoutCredentials(sb.toString()), max);
    }

    /** Settings may put credentials into a repository URL (https://user:${env.TOKEN}@host/...): hide them. */
    static String withoutCredentials(String text) {
        return USERINFO.matcher(text).replaceAll("$1***@");
    }
}
