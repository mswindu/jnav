package dev.jnav.util;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Runs an external build tool with output going to a log file, never to our stdio. */
public final class Proc {
    public record Result(int exitCode, boolean timedOut, String output) {
        public boolean ok() {
            return !timedOut && exitCode == 0;
        }

        public List<String> tail(int n) {
            String[] lines = Text.lines(output);
            List<String> out = new ArrayList<>();
            for (int i = Math.max(0, lines.length - n); i < lines.length; i++) {
                if (!lines[i].isBlank()) out.add(lines[i]);
            }
            return out;
        }
    }

    private Proc() {}

    /**
     * Command for a wrapper script if there is one, otherwise for the tool on PATH.
     * On Windows scripts run through {@code cmd /c} with a relative name, so paths with spaces are safe.
     *
     * @param wrapper the script in {@code dir} or in a directory above it, or null
     */
    public static List<String> toolCommand(Path dir, Path wrapper, String tool) throws IOException {
        List<String> cmd = new ArrayList<>();
        if (Dirs.isWindows()) {
            cmd.add(cmdExe());
            cmd.add("/c");
        } else if (wrapper != null) {
            cmd.add("sh");
        }
        if (wrapper == null) requireOnPath(dir, tool);
        cmd.add(wrapper == null ? tool : wrapperPath(dir, wrapper));
        return cmd;
    }

    /**
     * How the wrapper script is named in a command that runs in {@code dir}. On Windows with {@code .\}: cmd may be told not to look
     * in the current directory (NoDefaultCurrentDirectoryInExePath). Elsewhere {@code ..} would lead out of the target of a link.
     */
    public static String wrapperPath(Path dir, Path wrapper) {
        if (Dirs.isWindows()) return ".\\" + dir.relativize(wrapper);
        return wrapper.getParent().equals(dir) ? wrapper.getFileName().toString() : wrapper.toString();
    }

    /**
     * {@code cmd.exe} by its full path. For a bare name Windows looks in the directory jnav was started in before its own:
     * that is the project the agent works in, which the user may not trust.
     */
    public static String cmdExe() {
        String windows = System.getenv("SystemRoot");
        return Path.of(windows == null ? "C:\\Windows" : windows, "System32", "cmd.exe").toString();
    }

    private static final Pattern SECRET_PROPERTY =
            Pattern.compile("^(\"?-D[^=]*(?i:pass|secret|token|credential|auth|pwd|key)[^=]*=).+?(\"?)$");

    /**
     * A {@code -Dname=value} argument whose name looks like a secret, with the value hidden (for logs and
     * reports); also when the argument is already wrapped in quotes for cmd.exe. Credentials in URLs are hidden too.
     */
    public static String masked(String arg) {
        return Text.withoutCredentials(SECRET_PROPERTY.matcher(arg).replaceFirst("$1***$2"));
    }

    /**
     * An argument for a command run through {@code cmd /c}, or null if it cannot be passed safely.
     * Java quotes an argument only when it has spaces, so {@code & | < > ^ ( )} would be read by cmd
     * (run another command, redirect into a file in the project, drop characters): such an argument is
     * wrapped in quotes here, which cmd passes through unchanged. A {@code "} or {@code %} cannot be
     * protected reliably ({@code %NAME%} is expanded even inside quotes).
     */
    public static String forCmd(String arg) {
        if (arg.indexOf('"') >= 0 || arg.indexOf('%') >= 0) return null;
        for (char c : new char[] {'&', '|', '<', '>', '^', '(', ')'}) {
            if (arg.indexOf(c) >= 0) return "\"" + arg + "\"";
        }
        return arg;
    }

    /** JAVA_HOME is unset or invalid and there is no java on PATH. */
    public static boolean needsJavaHome() {
        String jh = System.getenv("JAVA_HOME");
        if (jh != null && !jh.isBlank()) {
            try {
                if (Files.isDirectory(Path.of(jh.trim()))) return false;
            } catch (RuntimeException ignored) {
                // invalid path: treat as unset
            }
        }
        return findOnPath(Dirs.isWindows() ? List.of("java.exe") : List.of("java")) == null;
    }

    /** First file with one of the names in a PATH directory, or null. */
    public static Path findOnPath(List<String> names) {
        String path = System.getenv("PATH");
        if (path == null) path = System.getenv("Path");
        if (path == null) return null;
        for (String d : path.split(File.pathSeparator)) {
            if (d.isBlank()) continue;
            for (String n : names) {
                try {
                    Path p = Path.of(d.trim(), n);
                    // a relative entry means the directory jnav was started in, maybe a project the user does not trust
                    if (p.isAbsolute() && Files.isRegularFile(p)) return p;
                } catch (RuntimeException ignored) {
                    // invalid PATH entry
                }
            }
        }
        return null;
    }

    private static void requireOnPath(Path dir, String tool) throws IOException {
        List<String> names = Dirs.isWindows() ? List.of(tool + ".cmd", tool + ".bat", tool + ".exe") : List.of(tool);
        if (findOnPath(names) != null) return;
        throw new IOException("no " + tool + "w in " + dir + " and '" + tool + "' is not on PATH");
    }

    public static Result run(List<String> cmd, Path dir, Path logFile, Duration timeout) throws IOException {
        return run(cmd, dir, logFile, timeout, Map.of());
    }

    /** Runs with extra environment variables for the child. */
    public static Result run(List<String> cmd, Path dir, Path logFile, Duration timeout, Map<String, String> env) throws IOException {
        Files.createDirectories(logFile.getParent());
        Log.info("run in " + dir + ": " + String.join(" ", cmd.stream().map(Proc::masked).toList())
                + (env.isEmpty() ? "" : " with " + env.keySet()));
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile());
        pb.environment().putAll(env);
        if (!env.containsKey("JAVA_HOME") && needsJavaHome()) {
            // An agent started from a GUI often has neither JAVA_HOME nor java on PATH, and then mvn/gradlew
            // cannot start at all. The JDK jnav runs on is a working default for them.
            pb.environment().put("JAVA_HOME", System.getProperty("java.home"));
        }
        Process p = pb.start();
        // The child must never read our stdin: in MCP mode it carries the protocol.
        p.getOutputStream().close();
        boolean finished;
        try {
            finished = p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        if (!finished) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
        String out = hideCredentials(logFile, readLog(logFile));
        return new Result(finished ? p.exitValue() : -1, !finished, out);
    }

    /** The output without credentials in URLs; the log file is kept for the user, so it is written again without them. */
    private static String hideCredentials(Path logFile, String output) {
        String hidden = Text.withoutCredentials(output);
        if (!hidden.equals(output)) {
            try {
                Files.writeString(logFile, hidden, StandardCharsets.UTF_8);
            } catch (IOException e) {
                Log.warn("cannot hide the credentials in " + logFile, e);
            }
        }
        return hidden;
    }

    private static String readLog(Path f) {
        byte[] b;
        try {
            b = Files.readAllBytes(f);
        } catch (IOException e) {
            return "";
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            String nativeEnc = System.getProperty("native.encoding");
            try {
                return new String(b, nativeEnc != null ? Charset.forName(nativeEnc) : Charset.defaultCharset());
            } catch (RuntimeException ex) {
                return new String(b, StandardCharsets.ISO_8859_1);
            }
        }
    }
}
