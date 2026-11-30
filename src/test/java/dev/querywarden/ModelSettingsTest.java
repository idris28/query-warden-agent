package dev.querywarden;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

class ModelSettingsTest {

    @Test
    void defaultsAreSonnetForSqlAndHaikuForHelpers() {
        ModelSettings d = ModelSettings.fromMap(Map.of());
        assertEquals("claude-sonnet-5-5", d.sqlModel());
        assertEquals("medium", d.sqlEffort());
        assertEquals("claude-haiku-5-5", d.helperModel());
        assertEquals("low", d.helperEffort());
    }

    @Test
    void environmentOverridesEachSetting() {
        ModelSettings m = ModelSettings.fromMap(Map.of(
                "QW_SQL_MODEL", "claude-opus-5-5", "QW_SQL_EFFORT", "HIGH",
                "QW_HELPER_MODEL", " claude-sonnet-5-5 ", "QW_HELPER_EFFORT", ""));
        assertEquals("claude-opus-5-5", m.sqlModel());
        assertEquals("high", m.sqlEffort(), "effort is case-insensitive");
        assertEquals("claude-sonnet-5-5", m.helperModel(), "surrounding spaces are ignored");
        assertEquals("low", m.helperEffort(), "blank keeps the default");
    }

    @Test
    void rejectsInvalidValuesWithAClearMessage() {
        var e1 = assertThrows(IllegalArgumentException.class,
                () -> ModelSettings.fromMap(Map.of("QW_SQL_EFFORT", "extreme")));
        assertTrue(e1.getMessage().contains("QW_SQL_EFFORT") && e1.getMessage().contains("low, medium"));
        var e2 = assertThrows(IllegalArgumentException.class,
                () -> ModelSettings.fromMap(Map.of("QW_HELPER_MODEL", "gpt-5")));
        assertTrue(e2.getMessage().contains("doesn't look like a Claude model id"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelSettings.fromMap(Map.of("QW_SQL_MODEL", "claude-opus-5-5; rm -rf /")));
    }

    @Test
    void refusalFallbackOnlyForModelsThatSupportIt() {
        assertTrue(ModelSettings.supportsServerFallback("claude-opus-5-5"));
        assertTrue(ModelSettings.supportsServerFallback("claude-sonnet-5-5"));
        assertFalse(ModelSettings.supportsServerFallback("claude-haiku-5-5"), "Haiku 5.5 has no server-side fallback");
        assertFalse(ModelSettings.supportsServerFallback("claude-opus-4-8"));
    }

    @Test
    void routingIsOffUnlessASmallModelIsNamed() {
        assertEquals(false, ModelSettings.fromMap(Map.of()).routing());
        assertEquals(false, ModelSettings.fromMap(Map.of("QW_SQL_SMALL_MODEL", "off")).routing());
        ModelSettings r = ModelSettings.fromMap(Map.of("QW_SQL_SMALL_MODEL", "claude-haiku-5-5", "QW_SQL_SMALL_EFFORT", "low"));
        assertEquals(true, r.routing());
        assertEquals("claude-haiku-5-5", r.sqlSmallModel());
        assertEquals("low", r.sqlSmallEffort());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> ModelSettings.fromMap(Map.of("QW_SQL_SMALL_MODEL", "gpt-4o-mini")));
    }

    @Test
    void routerSendsOnlyPlainQuestionsToTheSmallModel() {
        for (String q : java.util.List.of("How many orders are there per status?", "Which albums are by AC/DC?",
                "How many customers do we have in each US city?"))
            org.junit.jupiter.api.Assertions.assertTrue(RoutingSqlGenerator.simple(q, false), q);
        for (String q : java.util.List.of("Revenue per month in 2025", "Top 5 customers by spend", "What share of revenue is Electronics?",
                "How did revenue change from last year?", "Customers who never ordered", "now only Germany",
                "This question is far too long to count as a simple one for the small model to handle by itself"))
            org.junit.jupiter.api.Assertions.assertFalse(RoutingSqlGenerator.simple(q, false), q);
        org.junit.jupiter.api.Assertions.assertFalse(RoutingSqlGenerator.simple("How many orders?", true), "follow-ups go to the large model");
    }

    @Test
    void routerSendsOnlyQuestionsThatNameTheDataToTheSmallModel() {
        String prompt = """
                TABLE customers (
                    id integer
                    country text  -- values: BR, DE, US
                )
                TABLE orders (
                    customer_id integer
                    status text  -- values: delivered, pending
                )

                Metrics. When the question asks for one of these measures...
                - revenue: Money from orders that weren't cancelled.
                """;
        var vocab = RoutingSqlGenerator.vocabulary(prompt);
        org.junit.jupiter.api.Assertions.assertTrue(vocab.containsAll(java.util.List.of("customer", "country", "de", "pending", "revenue")), vocab.toString());
        for (String q : java.util.List.of("How many customers do we have?", "Revenue by country", "How many pending orders are there?"))
            org.junit.jupiter.api.Assertions.assertTrue(RoutingSqlGenerator.simple(q, false, vocab), q);
        for (String q : java.util.List.of("Show me the numbers for Germany", "How are we doing?", "What is the weather in Paris?"))
            org.junit.jupiter.api.Assertions.assertFalse(RoutingSqlGenerator.simple(q, false, vocab), q + ": names nothing in the data");
    }
}
