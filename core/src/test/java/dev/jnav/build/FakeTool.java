package dev.jnav.build;

import dev.jnav.util.Dirs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A script in place of {@code mvn} or {@code gradlew}: the first rule whose text its arguments contain says which files
 * it writes, what it prints and how it exits. It logs the arguments of each call.
 */
final class FakeTool {
    /** @param when  text in the arguments, "" for any
     *  @param files the files to write and their content */
    record Rule(String when, Map<Path, String> files, String output, int exitCode) {
        static Rule writes(String when, Path file, String content) {
            return new Rule(when, Map.of(file, content), "", 0);
        }

        static Rule fails(String when, String output) {
            return new Rule(when, Map.of(), output, 1);
        }

        static Rule does(String when, int exitCode) {
            return new Rule(when, Map.of(), "", exitCode);
        }
    }

    private final Path dir;
    private final Path log;

    /** @param dir an empty directory for the fake's own files, outside the project */
    FakeTool(Path dir) throws IOException {
        this.dir = Files.createDirectories(dir);
        this.log = dir.resolve("calls.log");
    }

    /** A Maven home with this fake as its {@code mvn}. */
    Path mavenHome(Rule... rules) throws IOException {
        Path bin = Files.createDirectories(dir.resolve("home/bin"));
        script(bin.resolve(Dirs.isWindows() ? "mvn.cmd" : "mvn"), rules);
        return bin.getParent();
    }

    /** Writes the script, for this system: {@code .cmd}/{@code .bat} on Windows, sh elsewhere. */
    void script(Path script, Rule... rules) throws IOException {
        List<String> lines = new ArrayList<>();
        boolean windows = Dirs.isWindows();
        lines.addAll(windows ? List.of("@echo off", ">>\"" + log + "\" echo %*") : List.of("#!/bin/sh", "echo \"$*\" >> '" + log + "'"));
        String name = script.getFileName().toString();
        for (int i = 0; i < rules.length; i++) {
            Rule r = rules[i];
            Path prepared = Files.createDirectories(dir.resolve(name + "-" + i));
            Path output = Files.writeString(prepared.resolve("output"), r.output());
            List<String> body = new ArrayList<>();
            int n = 0;
            for (Map.Entry<Path, String> f : r.files().entrySet()) {
                Path content = Files.writeString(prepared.resolve("file" + n++), f.getValue(), StandardCharsets.UTF_8);
                body.add(windows ? "copy /Y \"" + content + "\" \"" + f.getKey() + "\" >nul" : "cp '" + content + "' '" + f.getKey() + "'");
            }
            // from a file: echo would change quotes and brackets
            body.add(windows ? "type \"" + output + "\"" : "cat '" + output + "'");
            body.add(windows ? "exit /b " + r.exitCode() : "exit " + r.exitCode());
            if (windows) {
                lines.add("echo %* | \"%SystemRoot%\\System32\\findstr.exe\" /L /C:\"" + (r.when().isEmpty() ? " " : r.when()) + "\" >nul || goto after" + i);
                lines.addAll(body);
                lines.add(":after" + i);
            } else {
                lines.add("case \"$* \" in *'" + r.when() + "'*)");
                lines.addAll(body);
                lines.add(";; esac");
            }
        }
        lines.add(windows ? "exit /b 99" : "exit 99");
        Files.writeString(script, String.join(windows ? "\r\n" : "\n", lines) + (windows ? "\r\n" : "\n"));
    }

    /** The arguments of each call so far. */
    List<String> calls() throws IOException {
        if (!Files.isRegularFile(log)) return List.of();
        return Files.readAllLines(log, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).toList();
    }
}
