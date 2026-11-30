package dev.querywarden;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Appends lines to the logs QueryWarden keeps (the audit log, alerts, settings changes) and keeps them
 * from growing forever: when a file would pass {@code QW_LOG_MAX_MB} (default 20 MB) it becomes
 * {@code <file>.1}, older ones move up ({@code .2}, {@code .3}, …) and anything beyond {@code QW_LOG_KEEP}
 * (default 5) is deleted. So each log takes at most about (keep + 1) × max on disk, and the oldest
 * entries, which hold the oldest questions, are the first to go.
 *
 * <p>{@code feedback.jsonl} is deliberately not rotated: it holds open review items that must not be
 * dropped, and it grows only when people give feedback.
 */
public final class LogFiles {

    public static final int DEFAULT_MAX_MB = 20;
    public static final int DEFAULT_KEEP = 5;
    private static final ConcurrentHashMap<Path, Object> LOCKS = new ConcurrentHashMap<>();

    private LogFiles() {}

    /** Appends one line (a newline is added), rotating first if the file would pass the size limit. */
    public static void append(Path file, String line) throws IOException {
        append(file, line, maxBytes(), keep());
    }

    static void append(Path file, String line, long maxBytes, int keep) throws IOException {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        Object lock = LOCKS.computeIfAbsent(file.toAbsolutePath().normalize(), p -> new Object());
        synchronized (lock) {
            if (Files.exists(file)) {
                long size = Files.size(file);
                if (size > 0 && size + bytes.length > maxBytes) rotate(file, keep);
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    /** file → file.1 → file.2 …; the one past {@code keep} is deleted (keep 0: the file is just cleared). */
    static void rotate(Path file, int keep) throws IOException {
        if (keep <= 0) {
            Files.deleteIfExists(file);
            return;
        }
        Files.deleteIfExists(numbered(file, keep));
        for (int i = keep - 1; i >= 1; i--) {
            Path from = numbered(file, i);
            if (Files.exists(from)) Files.move(from, numbered(file, i + 1), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(file, numbered(file, 1), StandardCopyOption.REPLACE_EXISTING);
    }

    static Path numbered(Path file, int n) {
        return file.resolveSibling(file.getFileName() + "." + n);
    }

    static long maxBytes() {
        return (long) setting("QW_LOG_MAX_MB", DEFAULT_MAX_MB, 1, 100_000) * 1024 * 1024;
    }

    static int keep() {
        return setting("QW_LOG_KEEP", DEFAULT_KEEP, 0, 1000);
    }

    private static int setting(String key, int def, int min, int max) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) return def;
        try {
            int n = Integer.parseInt(v.strip());
            if (n >= min && n <= max) return n;
        } catch (NumberFormatException ignored) {
            // fall through
        }
        System.err.println("warning: " + key + "='" + v + "' isn't a whole number from " + min + " to " + max
                + "; using " + def + ".");
        return def;
    }
}
