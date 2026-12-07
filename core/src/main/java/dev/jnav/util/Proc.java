package dev.jnav.util;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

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
     * Command for a project-local wrapper script if present, otherwise for the tool on PATH.
     * On Windows scripts run through {@code cmd /c} with a relative name, so paths with spaces are safe.
     */
    public static List<String> toolCommand(Path dir, String unixWrapper, String winWrapper, String tool) throws IOException {
        List<String> cmd = new ArrayList<>();
        if (Dirs.isWindows()) {
            cmd.add("cmd.exe");
            cmd.add("/c");
            if (Files.isRegularFile(dir.resolve(winWrapper))) {
                // ".\" because cmd may be told not to look in the current directory (NoDefaultCurrentDirectoryInExePath)
                cmd.add(".\\" + winWrapper);
            } else {
                requireOnPath(dir, tool, winWrapper);
                cmd.add(tool);
            }
        } else if (Files.isRegularFile(dir.resolve(unixWrapper))) {
            cmd.add("sh");
            cmd.add(unixWrapper);
        } else {
            requireOnPath(dir, tool, unixWrapper);
            cmd.add(tool);
        }
        return cmd;
    }

    private static void requireOnPath(Path dir, String tool, String wrapper) throws IOException {
        String path = System.getenv("PATH");
        if (path == null) path = System.getenv("Path");
        List<String> names = Dirs.isWindows() ? List.of(tool + ".cmd", tool + ".bat", tool + ".exe") : List.of(tool);
        if (path != null) {
            for (String d : path.split(java.io.File.pathSeparator)) {
                if (d.isBlank()) continue;
                for (String n : names) {
                    try {
                        if (Files.isRegularFile(Path.of(d.trim(), n))) return;
                    } catch (RuntimeException ignored) {
                        // invalid PATH entry
                    }
                }
            }
        }
        throw new IOException("no " + wrapper + " in " + dir + " and '" + tool + "' is not on PATH");
    }

    public static Result run(List<String> cmd, Path dir, Path logFile, Duration timeout) throws IOException {
        Files.createDirectories(logFile.getParent());
        Log.info("run in " + dir + ": " + String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile());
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
        String out = readLog(logFile);
        return new Result(finished ? p.exitValue() : -1, !finished, out);
    }

    private static String readLog(Path f) {
        byte[] b;
        try {
            b = Files.readAllBytes(f);
        } catch (IOException e) {
            return "";
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            String nativeEnc = System.getProperty("native.encoding");
            try {
                return new String(b, nativeEnc != null ? Charset.forName(nativeEnc) : Charset.defaultCharset());
            } catch (RuntimeException ex) {
                return new String(b, StandardCharsets.ISO_8859_1);
            }
        }
    }
}
