package dev.querywarden;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Logs are rotated by size, so they can't grow forever, and the oldest entries go first. */
class LogFilesTest {

    @Test
    void rotatesAtTheLimitAndKeepsOnlyTheNewestCopies(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("audit.jsonl");
        for (int i = 1; i <= 10; i++) LogFiles.append(log, "{\"n\":" + i + "}", 20, 2);   // each line is 9 bytes
        assertEquals(List.of("{\"n\":9}", "{\"n\":10}"), Files.readAllLines(log), "the newest lines are in the file itself");
        assertEquals(List.of("{\"n\":7}", "{\"n\":8}"), Files.readAllLines(LogFiles.numbered(log, 1)));
        assertEquals(List.of("{\"n\":5}", "{\"n\":6}"), Files.readAllLines(LogFiles.numbered(log, 2)));
        assertFalse(Files.exists(LogFiles.numbered(log, 3)), "nothing kept beyond the limit");
    }

    @Test
    void keepZeroJustStartsAFreshFile(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("alerts.jsonl");
        LogFiles.append(log, "first", 8, 0);
        LogFiles.append(log, "second", 8, 0);
        assertEquals(List.of("second"), Files.readAllLines(log));
        assertFalse(Files.exists(LogFiles.numbered(log, 1)));
    }

    @Test
    void createsMissingFoldersAndStaysUnderTheDefaultLimitNormally(@TempDir Path dir) throws Exception {
        Path log = dir.resolve(".querywarden").resolve("policy-changes.jsonl");
        LogFiles.append(log, "{\"ok\":true}");
        assertTrue(Files.exists(log));
        assertEquals(20L * 1024 * 1024, LogFiles.maxBytes());
        assertEquals(5, LogFiles.keep());
    }
}
