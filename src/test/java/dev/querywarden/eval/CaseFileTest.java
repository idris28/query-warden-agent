package dev.querywarden.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** The evaluation questions file is valid, and its readable copy is up to date. */
class CaseFileTest {

    @Test
    void casesFileIsValid() throws Exception {
        var cases = EvalRunner.load(Path.of("eval/cases.yaml"));   // also rejects duplicate ids
        assertFalse(cases.isEmpty());
        for (var c : cases) {
            assertFalse(c.question().isBlank(), c.id() + " has no question");
            assertFalse(c.tags().isEmpty(), c.id() + " has no tag");
            if (c.answer()) assertFalse(c.references().isEmpty(), c.id() + " has no reference SQL");
            else assertTrue(c.references().isEmpty(), c.id() + ": decline and clarify questions have no reference");
        }
    }

    @Test
    void readableListMatchesTheCasesFile() throws Exception {
        String expected = EvalRunner.caseListMarkdown(EvalRunner.load(Path.of("eval/cases.yaml")));
        assertEquals(expected, Files.readString(Path.of("eval/CASES.md")),
                "eval/CASES.md is out of date: run `java -jar target/querywarden.jar eval --list` and commit it");
    }

    @Test
    void realQuestionsBecomeDraftCasesThatLoad(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path audit = dir.resolve("audit.jsonl");
        Files.writeString(audit, String.join("\n",
                "{\"ts\":\"t1\",\"client\":\"web 1.2.3.4\",\"status\":\"ok\",\"question\":\"Orders per status?\",\"sql\":\"SELECT status, COUNT(*) FROM orders GROUP BY status\"}",
                "{\"ts\":\"t2\",\"client\":\"web 1.2.3.4\",\"status\":\"ok\",\"question\":\"orders per status\",\"sql\":\"SELECT status, COUNT(*) FROM orders GROUP BY status\"}",
                "{\"ts\":\"t3\",\"client\":\"web\",\"status\":\"unanswerable\",\"question\":\"Show salaries\",\"sql\":\"\"}",
                "{\"ts\":\"t4\",\"client\":\"mcp\",\"status\":\"clarify\",\"question\":\"Which suppliers matter most?\",\"sql\":\"\"}",
                "{\"ts\":\"t5\",\"client\":\"eval\",\"status\":\"ok\",\"question\":\"from the evaluation\",\"sql\":\"SELECT 1\"}",
                "{\"ts\":\"t6\",\"client\":\"web\",\"status\":\"failed\",\"question\":\"broken\",\"sql\":\"\"}",
                "{\"ts\":\"t7\",\"client\":\"web\",\"status\":\"ok\",\"question\":\"How many customers do we have?\",\"sql\":\"SELECT COUNT(*) FROM customers\"}"));
        var existing = EvalRunner.load(Path.of("eval/cases.yaml"));   // has "How many customers do we have?"
        Path out = dir.resolve("drafts.yaml");
        EvalRunner.draftFromAudit(audit, existing, out);
        var drafts = EvalRunner.load(out);   // the drafts are valid cases
        assertEquals(java.util.List.of("orders per status", "Show salaries", "Which suppliers matter most?"),
                drafts.stream().map(EvalRunner.EvalCase::question).toList(),
                "one case per question (newest wording), no evaluation runs, failures or questions already in the set");
        assertEquals("decline", drafts.get(1).expect());
        assertEquals("clarify", drafts.get(2).expect());
        assertTrue(Files.readString(out).contains("asked 2 times"));
    }
}
