package dev.jnav.build;

import dev.jnav.util.Dirs;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Files the {@code mvn} script itself runs before Maven starts: {@code ~/.mavenrc} (and
 * {@code /etc/mavenrc}, {@code /usr/local/etc/mavenrc}) on Linux/macOS,
 * {@code %USERPROFILE%\mavenrc_pre.cmd|.bat} on Windows. Maven reads them on its own, since jnav runs
 * the real {@code mvn}; jnav only needs to know which variables they set (to tell a missing variable from
 * a set one) and their content for the cache key. They are parsed, never executed: simple assignments
 * only. A value that refers to other variables ({@code $X}, {@code %X%}) counts as set, with an unknown value.
 */
final class MavenRc {
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern ASSIGN = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)=(.*)$");
    private static final Pattern SET_QUOTED = Pattern.compile("^@?set\\s+\"([A-Za-z_][A-Za-z0-9_]*)=(.*?)\"\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SET_PLAIN = Pattern.compile("^@?set\\s+([A-Za-z_][A-Za-z0-9_]*)=(.*)$", Pattern.CASE_INSENSITIVE);

    private MavenRc() {}

    /** The rc files the mvn script of this OS reads, existing or not; none when MAVEN_SKIP_RC is set. */
    static List<Path> files(boolean skipped) {
        if (skipped) return List.of();
        List<Path> out = new ArrayList<>();
        if (Dirs.isWindows()) {
            String profile = System.getenv("USERPROFILE");
            Path home = profile != null ? Path.of(profile) : Dirs.home();
            out.add(home.resolve("mavenrc_pre.bat"));
            out.add(home.resolve("mavenrc_pre.cmd"));
        } else {
            out.add(Path.of("/usr/local/etc/mavenrc"));
            out.add(Path.of("/etc/mavenrc"));
            out.add(Dirs.home().resolve(".mavenrc"));
        }
        return out;
    }

    /** Variables the rc files give to Maven's process (exported ones on Unix), later files win. */
    static Map<String, String> variables(boolean skipped) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Path f : files(skipped)) {
            if (!Files.isRegularFile(f)) continue;
            List<String> lines = readLines(f);
            out.putAll(Dirs.isWindows() ? parseCmd(lines) : parseSh(lines));
        }
        return out;
    }

    /** UTF-8, or byte by byte for a .cmd in an OEM/ANSI code page: names are ASCII either way. */
    private static List<String> readLines(Path f) {
        try {
            byte[] b = Files.readAllBytes(f);
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
            } catch (CharacterCodingException e) {
                text = new String(b, StandardCharsets.ISO_8859_1);
            }
            return List.of(text.split("\\R"));
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    static Map<String, String> parseSh(List<String> lines) {
        Map<String, String> assigned = new LinkedHashMap<>();
        Set<String> exported = new HashSet<>();
        boolean allExport = false;
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            // "A=1; export A" - split simple command lists (not inside quotes)
            List<String> commands = line.indexOf('"') < 0 && line.indexOf('\'') < 0 ? List.of(line.split(";|&&")) : List.of(line);
            for (String cmd : commands) {
                String c = cmd.strip();
                if (c.equals("set -a") || c.equals("set -o allexport")) {
                    allExport = true;
                    continue;
                }
                if (c.equals("set +a") || c.equals("set +o allexport")) {
                    allExport = false;
                    continue;
                }
                boolean export = c.startsWith("export ");
                List<String> words = MavenSetup.splitCommandLine(export ? c.substring(7) : c);
                if (!export && words.size() != 1) continue; // a command, not an assignment
                for (String w : words) {
                    Matcher m = ASSIGN.matcher(w);
                    if (m.matches()) {
                        assigned.put(m.group(1), m.group(2));
                        if (export || allExport) exported.add(m.group(1));
                    } else if (export && NAME.matcher(w).matches()) {
                        exported.add(w);
                    }
                }
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        assigned.forEach((k, v) -> { if (exported.contains(k)) out.put(k, v); });
        return out;
    }

    static Map<String, String> parseCmd(List<String> lines) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String raw : lines) {
            String line = raw.strip();
            Matcher m = SET_QUOTED.matcher(line);
            if (m.matches()) {
                out.put(m.group(1), m.group(2));
                continue;
            }
            m = SET_PLAIN.matcher(line);
            if (m.matches()) out.put(m.group(1), m.group(2)); // cmd keeps quotes in the value of set A="x"
        }
        return out;
    }

    /** {@code ~/.mavenrc} exists on Windows, where mvn.cmd does not read it (a common surprise). */
    static Path ignoredUnixRcOnWindows() {
        if (!Dirs.isWindows()) return null;
        Path f = Dirs.home().resolve(".mavenrc");
        return Files.isRegularFile(f) ? f : null;
    }
}
