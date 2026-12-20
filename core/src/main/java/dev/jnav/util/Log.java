package dev.jnav.util;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** File log in the cache directory. Never writes to stdout. */
public final class Log {
    private static final Object LOCK = new Object();
    private static final long MAX_SIZE = 5_000_000;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private Log() {}

    public static Path file() {
        return Dirs.cacheDir().resolve("logs").resolve("jnav.log");
    }

    public static void info(String msg) {
        write("INFO", msg, null);
    }

    public static void warn(String msg, Throwable t) {
        write("WARN", msg, t);
    }

    public static void error(String msg, Throwable t) {
        write("ERROR", msg, t);
    }

    private static void write(String level, String msg, Throwable t) {
        StringBuilder sb = new StringBuilder();
        sb.append(LocalDateTime.now().format(TS)).append(" [").append(ProcessHandle.current().pid()).append("] ")
                .append(level).append(' ').append(Text.withoutCredentials(msg)).append(System.lineSeparator());
        if (t != null) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            sb.append(Text.withoutCredentials(sw.toString()));
        }
        synchronized (LOCK) {
            try {
                Path f = file();
                Files.createDirectories(f.getParent());
                if (Files.exists(f) && Files.size(f) > MAX_SIZE) {
                    Files.move(f, f.resolveSibling("jnav.log.1"), StandardCopyOption.REPLACE_EXISTING);
                }
                // not writeString: it refuses text with half a surrogate pair, and the line would be lost
                Files.write(f, sb.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException | RuntimeException ignored) {
                // logging must never break the tool
            }
        }
    }
}
