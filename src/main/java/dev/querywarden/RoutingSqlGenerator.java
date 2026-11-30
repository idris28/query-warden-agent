package dev.querywarden;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Sends simple questions to a small, fast model first and everything else to the large one. "Simple" is
 * decided from the question's words, with no extra AI call: short, standalone, none of the signs of a
 * harder query (time series, comparisons, rankings, shares, "never", follow-ups), and it must name
 * something in the data: a table, a column, a category value, a metric or a business term, read from the
 * schema text Claude is given. Vague questions ("the numbers for Germany", "how are we doing?") name none
 * of these, so they go straight to the large model, which asks what is meant. If the small model's
 * attempt fails in any way (a query rejected by the checks or by the database, a refusal, a clarifying
 * question), the large model takes the question over from the start, so routing can cost a little time
 * but not correctness of the checks.
 */
public final class RoutingSqlGenerator implements SqlGenerator {

    static final int MAX_SIMPLE_WORDS = 14;
    /** Signs that a question needs more than a count, a list or a simple grouping. */
    static final Pattern HARD = Pattern.compile("(?i)\\b("
            + "month|months|monthly|week|weekly|quarter|quarterly|year|years|yearly|annual|daily|trend|over time|growth|grow|"
            + "change|changed|increase|decrease|compare|compared|comparison|versus|vs|between|difference|"
            + "percent|percentage|share|ratio|proportion|rate|"
            + "top|most|least|best|worst|highest|lowest|largest|smallest|biggest|rank|ranking|"
            + "average|avg|median|mean|running|cumulative|"
            + "never|without|not|except|only|both|either|neither|"
            + "previous|last|since|before|after|latest|recent|first|"
            + "why|how did|popular)\\b|%");

    private final SqlGenerator small;
    private final SqlGenerator large;

    public RoutingSqlGenerator(SqlGenerator small, SqlGenerator large) {
        this.small = small;
        this.large = large;
    }

    /** True if the question looks simple enough for the small model (without checking it names the data). */
    public static boolean simple(String question, boolean followUp) {
        return simple(question, followUp, java.util.Set.of());
    }

    /**
     * True if the question looks simple enough for the small model. With a non-empty {@code vocabulary}
     * (from {@link #vocabulary}), it must also name at least one of those words.
     */
    public static boolean simple(String question, boolean followUp, java.util.Set<String> vocabulary) {
        if (followUp || question == null) return false;
        String q = question.strip().toLowerCase(Locale.ROOT);
        if (q.isEmpty() || q.split("\\s+").length > MAX_SIMPLE_WORDS) return false;
        if (QueryWardenAgent.looksLikeFollowUp(q)) return false;
        if (HARD.matcher(q).find()) return false;
        if (vocabulary.isEmpty()) return true;
        for (String w : TableSelector.words(q)) if (vocabulary.contains(w)) return true;
        return false;
    }

    private static final java.util.regex.Pattern TABLE_LINE = java.util.regex.Pattern.compile("(?m)^TABLE (\\w+) \\(");
    private static final java.util.regex.Pattern COLUMN_LINE = java.util.regex.Pattern.compile("(?m)^ {4}(\\w+) [^\\n]*$");
    private static final java.util.regex.Pattern VALUES = java.util.regex.Pattern.compile("-- [^\\n]*?values: ([^\\n;]+)");
    private static final java.util.regex.Pattern TERM_LINE = java.util.regex.Pattern.compile("(?m)^- ([A-Za-z][\\w ]{0,40}):\\s");
    /** Words too general to show that a question is about the data. */
    static final java.util.Set<String> GENERIC = java.util.Set.of("id", "name", "date", "type", "the", "and", "for", "per",
            "total", "count", "number", "numbers", "value", "values", "question", "questions", "clarifying", "status_code",
            "created", "updated", "time", "code", "description");

    /**
     * The words that name something in the data, read from the schema text in Claude's prompt: table and
     * column names (and their parts), category values, and metric and business-definition terms.
     */
    static java.util.Set<String> vocabulary(String prompt) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (prompt == null) return out;
        java.util.function.Consumer<String> add = text -> {
            for (String w : TableSelector.words(text.replace('_', ' ')))
                if (w.length() >= 2 && !GENERIC.contains(w)) out.add(w);
        };
        var m = TABLE_LINE.matcher(prompt);
        while (m.find()) add.accept(m.group(1));
        m = COLUMN_LINE.matcher(prompt);
        while (m.find()) if (!m.group(1).equals("FK")) add.accept(m.group(1));
        m = VALUES.matcher(prompt);
        while (m.find()) for (String v : m.group(1).split(",")) add.accept(v.strip());
        m = TERM_LINE.matcher(prompt);
        while (m.find()) add.accept(m.group(1));
        return out;
    }

    private final java.util.Map<String, java.util.Set<String>> vocabularies = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public Conversation open(String systemPrompt) {
        return large.open(systemPrompt);
    }

    @Override
    public Conversation open(String systemPrompt, String question, boolean followUp) {
        // the prompt holds the schema; read its vocabulary once per prompt (it changes only on reload)
        if (vocabularies.size() > 50) vocabularies.clear();
        java.util.Set<String> vocab = vocabularies.computeIfAbsent(systemPrompt, RoutingSqlGenerator::vocabulary);
        if (!simple(question, followUp, vocab)) return large.open(systemPrompt);
        return new Conversation() {
            private Conversation current = small.open(systemPrompt);
            private boolean escalated;

            @Override
            public Output send(String userText) {
                return current.send(userText);
            }

            @Override
            public boolean escalate() {
                if (escalated) return false;
                escalated = true;
                current = large.open(systemPrompt);
                return true;
            }
        };
    }
}
