package dev.querywarden;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Sends simple questions to a small, fast model first and everything else to the large one. "Simple" is
 * decided from the question's words, with no extra AI call: short, standalone, and none of the signs of
 * a harder query (time series, comparisons, rankings, shares, "never", follow-ups). If the small model's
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

    /** True if the question looks simple enough for the small model. */
    public static boolean simple(String question, boolean followUp) {
        if (followUp || question == null) return false;
        String q = question.strip().toLowerCase(Locale.ROOT);
        if (q.isEmpty() || q.split("\\s+").length > MAX_SIMPLE_WORDS) return false;
        if (QueryWardenAgent.looksLikeFollowUp(q)) return false;
        return !HARD.matcher(q).find();
    }

    @Override
    public Conversation open(String systemPrompt) {
        return large.open(systemPrompt);
    }

    @Override
    public Conversation open(String systemPrompt, String question, boolean followUp) {
        if (!simple(question, followUp)) return large.open(systemPrompt);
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
