package dev.querywarden;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.anthropic.models.beta.messages.BetaOutputConfig;

/**
 * Which Claude model and effort level each job uses. Read from environment variables, so they can be
 * changed without rebuilding:
 * <ul>
 *   <li>{@code QW_SQL_MODEL} / {@code QW_SQL_EFFORT}: writing the SQL (default Claude Sonnet 5.5, medium);
 *       accuracy matters most here, so check any change with the evaluation</li>
 *   <li>{@code QW_HELPER_MODEL} / {@code QW_HELPER_EFFORT}: example questions, summaries and follow-ups
 *       (default Claude Haiku 5.5, low); simple jobs where speed and cost matter more</li>
 * </ul>
 * Model choice isn't a guardrail, so it lives here rather than in policy.yaml.
 */
public record ModelSettings(String sqlModel, String sqlEffort, String helperModel, String helperEffort,
                            String sqlSmallModel, String sqlSmallEffort) {

    /** Without routing: every question goes to {@code sqlModel}. */
    public ModelSettings(String sqlModel, String sqlEffort, String helperModel, String helperEffort) {
        this(sqlModel, sqlEffort, helperModel, helperEffort, "", "medium");
    }

    /** Routing: simple questions go to {@code sqlSmallModel} first ({@code QW_SQL_SMALL_MODEL}); "" means off. */
    public boolean routing() {
        return !sqlSmallModel.isEmpty();
    }

    /**
     * Claude Sonnet 5.5: in the 2026-11-25 evaluation it matched Claude Opus 5.5 on all 34 questions
     * at less than half the cost per question. Set QW_SQL_MODEL=claude-opus-5-5 to go back.
     */
    public static final String DEFAULT_SQL_MODEL = "claude-sonnet-5-5";
    public static final String DEFAULT_HELPER_MODEL = "claude-haiku-5-5";
    static final Set<String> EFFORTS = Set.of("low", "medium", "high", "xhigh", "max");
    private static final Pattern MODEL_ID = Pattern.compile("claude-[a-z0-9][a-z0-9.-]*");

    /**
     * Models that accept the server-side refusal fallback ({@code fallbacks: "default"}). Others, such as
     * Claude Haiku 5.5, have none and must not be sent the parameter.
     */
    static final Set<String> SERVER_FALLBACK_MODELS = Set.of(
            "claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5");

    public static ModelSettings defaults() {
        return new ModelSettings(DEFAULT_SQL_MODEL, "medium", DEFAULT_HELPER_MODEL, "low");
    }

    public static ModelSettings fromEnv() {
        return from(System::getenv);
    }

    /** Reads the four settings through {@code env}; blank or missing values keep the defaults. */
    static ModelSettings from(Function<String, String> env) {
        ModelSettings d = defaults();
        return new ModelSettings(
                model(env, "QW_SQL_MODEL", d.sqlModel()),
                effort(env, "QW_SQL_EFFORT", d.sqlEffort()),
                model(env, "QW_HELPER_MODEL", d.helperModel()),
                effort(env, "QW_HELPER_EFFORT", d.helperEffort()),
                smallModel(env.apply("QW_SQL_SMALL_MODEL")),
                effort(env, "QW_SQL_SMALL_EFFORT", d.sqlSmallEffort()));
    }

    /** "", "off" or "none" turn routing off; anything else must be a Claude model id. */
    private static String smallModel(String v) {
        if (v == null || v.isBlank() || v.strip().equalsIgnoreCase("off") || v.strip().equalsIgnoreCase("none")) return "";
        return model(k -> v, "QW_SQL_SMALL_MODEL", "");
    }

    public static ModelSettings fromMap(Map<String, String> values) {
        return from(values::get);
    }

    /** The settings by the names the web page and models.json use; "off" when routing is off. */
    public Map<String, String> pageValues() {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put("sql_model", sqlModel);
        m.put("sql_effort", sqlEffort);
        m.put("helper_model", helperModel);
        m.put("helper_effort", helperEffort);
        m.put("sql_small_model", routing() ? sqlSmallModel : "off");
        m.put("sql_small_effort", sqlSmallEffort);
        return m;
    }

    /** These settings with some changed (page names, as in {@link #pageValues()}); checked like the QW_* variables. */
    public ModelSettings with(Map<String, String> changes) {
        Map<String, String> m = new java.util.LinkedHashMap<>(pageValues());
        changes.forEach((k, v) -> { if (m.containsKey(k) && v != null && !v.isBlank()) m.put(k, v.strip()); });
        return fromMap(Map.of("QW_SQL_MODEL", m.get("sql_model"), "QW_SQL_EFFORT", m.get("sql_effort"),
                "QW_HELPER_MODEL", m.get("helper_model"), "QW_HELPER_EFFORT", m.get("helper_effort"),
                "QW_SQL_SMALL_MODEL", m.get("sql_small_model"), "QW_SQL_SMALL_EFFORT", m.get("sql_small_effort")));
    }

    private static String model(Function<String, String> env, String key, String def) {
        String v = env.apply(key);
        if (v == null || v.isBlank()) return def;
        v = v.strip();
        if (!MODEL_ID.matcher(v).matches())
            throw new IllegalArgumentException(key + "='" + v + "' doesn't look like a Claude model id (e.g. "
                    + DEFAULT_SQL_MODEL + ").");
        return v;
    }

    private static String effort(Function<String, String> env, String key, String def) {
        String v = env.apply(key);
        if (v == null || v.isBlank()) return def;
        v = v.strip().toLowerCase(Locale.ROOT);
        if (!EFFORTS.contains(v))
            throw new IllegalArgumentException(key + "='" + v + "' must be one of low, medium, high, xhigh, max.");
        return v;
    }

    public static boolean supportsServerFallback(String model) {
        return SERVER_FALLBACK_MODELS.contains(model);
    }

    static BetaOutputConfig.Effort effortValue(String effort) {
        return switch (effort) {
            case "low" -> BetaOutputConfig.Effort.LOW;
            case "high" -> BetaOutputConfig.Effort.HIGH;
            case "xhigh" -> BetaOutputConfig.Effort.XHIGH;
            case "max" -> BetaOutputConfig.Effort.MAX;
            default -> BetaOutputConfig.Effort.MEDIUM;
        };
    }
}
