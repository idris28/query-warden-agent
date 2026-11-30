package dev.querywarden;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.staticfiles.Location;

/**
 * The web page's server. It runs the same {@link QueryWardenAgent} as the command line; the browser
 * never talks to the database or to Claude directly.
 *
 * <p>First version: local use only. Protections on top of the agent's guardrails:
 * <ul>
 *   <li>listens on a loopback address only, and refuses to start on any other;</li>
 *   <li>rejects requests whose {@code Host} header isn't local (blocks DNS-rebinding tricks) and
 *       cross-site {@code Origin}s;</li>
 *   <li>accepts only small JSON bodies on the API;</li>
 *   <li>rate limit per client and a cap on questions in progress, to protect the API bill;</li>
 *   <li>strict Content-Security-Policy and other security headers on every response;</li>
 *   <li>errors return plain messages only, never stack traces.</li>
 * </ul>
 */

import static dev.querywarden.WebServer.*;

/**
 * The Settings panel: what is in effect ({@code /api/settings}) and changing it from the page
 * ({@code /api/settings/edit|preview|save|undo}), through {@link PolicyEditor} and {@link ModelSwitch}.
 */
final class SettingsRoutes {

    private final WebServer web;

    SettingsRoutes(WebServer web) {
        this.web = web;
    }

    volatile String policySource = "not given";

    volatile ModelSettings models = ModelSettings.defaults();

    volatile boolean fallbacksRequested = true;

    volatile Supplier<Map<String, Object>> liveStatus = () -> Map.of("enabled", false);

    /**
     * The settings in effect, for the page's read-only Settings panel. Never includes secrets (API key,
     * database passwords or URL). Blocked columns are counted, not named: their names are kept out of
     * the page just as they are kept out of what Claude sees.
     */
    void settings(Context ctx) {
        WebServer.Runtime rt = web.runtime.get();
        List<Map<String, Object>> blocked = new ArrayList<>();
        rt.policy().blockedColumns().entrySet().stream().sorted(Map.Entry.comparingByKey())
                .filter(e -> !e.getValue().isEmpty() && rt.policy().tableAllowed(e.getKey()))
                .forEach(e -> blocked.add(Map.of("table", e.getKey(), "count", e.getValue().size())));

        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("max_rows", rt.policy().maxRows());
        limits.put("timeout_ms", rt.policy().timeoutMillis());
        limits.put("max_joins", rt.policy().maxJoins());
        limits.put("max_selects", rt.policy().maxSelects());
        limits.put("max_question_chars", rt.policy().maxQuestionChars());
        limits.put("max_sql_chars", rt.policy().maxSqlChars());
        limits.put("max_tables_in_prompt", rt.policy().maxTablesInPrompt());

        Map<String, Object> pol = new LinkedHashMap<>();
        pol.put("source", rt.policySource() != null ? rt.policySource() : policySource);
        pol.put("loaded_at", rt.loadedAt().toString());
        pol.put("schema", rt.policy().schema());
        pol.put("allowed_tables", rt.policy().allowedTables().stream().sorted().toList());
        pol.put("blocked_columns", blocked);
        pol.put("masked_columns", rt.policy().maskedColumns().stream().sorted().toList());
        pol.put("blocked_functions", rt.policy().blockedFunctions().size());
        pol.put("limits", limits);
        pol.put("examples_source", rt.examples().source());
        pol.put("share_results_with_ai", rt.policy().shareResultsWithAi());
        pol.put("definitions", rt.policy().definitions());
        pol.put("share_category_values", rt.policy().shareCategoryValues());
        pol.put("ask_clarifying_questions", rt.policy().askClarifyingQuestions());
        Map<String, Object> metrics = new LinkedHashMap<>();
        rt.policy().metrics().forEach((name, m) -> metrics.put(name, Map.of("description", m.description(),
                "sql", m.query(name), "time_column", m.timeColumn())));
        pol.put("metrics", metrics);
        pol.put("tables_per_question", rt.tables().size() > rt.policy().maxTablesInPrompt()
                ? "the most relevant " + rt.policy().maxTablesInPrompt() + " of " + rt.tables().size()
                : "all " + rt.tables().size());

        Map<String, Object> ai = new LinkedHashMap<>();
        ModelSettings models = currentModels();
        ai.put("sql_model", models.sqlModel());
        ai.put("sql_effort", models.sqlEffort());
        ai.put("helper_model", models.helperModel());
        ai.put("helper_effort", models.helperEffort());
        ai.put("sql_small_model", models.routing() ? models.sqlSmallModel() : "");
        ai.put("sql_small_effort", models.sqlSmallEffort());
        ai.put("helper_enabled", web.ai != AiHelper.NONE);
        ai.put("refusal_fallback_sql", fallbacksRequested && ModelSettings.supportsServerFallback(models.sqlModel()));
        ai.put("refusal_fallback_helper", fallbacksRequested && ModelSettings.supportsServerFallback(models.helperModel()));

        Map<String, Object> page = new LinkedHashMap<>();
        page.put("address", web.options.host() + ":" + web.boundPort);
        page.put("local_only", !web.options.sharing());
        page.put("signed_in_as", ctx.attribute("user"));
        try {
            page.put("people", web.options.sharing() ? web.options.users().list().size() : 0);
        } catch (java.io.IOException e) {
            page.put("people", 0);
        }
        page.put("questions_per_minute", web.options.perClientPerMinute());
        page.put("questions_at_once", web.options.maxInFlight());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("policy", pol);
        out.put("models", ai);
        out.put("web", page);
        out.put("live", liveStatus.get());
        out.put("undo_available", editor != null && !web.options.sharing() && editor.backupCount() > 0);
        out.put("how_to_change", editor != null
                ? "Changes made here are saved to " + editor.file().getFileName() + " (with a backup) and apply within seconds. "
                        + "You can also edit the file directly; it is picked up within 30 seconds."
                : Boolean.TRUE.equals(liveStatus.get().get("enabled"))
                        ? "Edit policy.yaml and it is picked up within 30 seconds."
                        : "Edit policy.yaml (rules) or the QW_* environment variables (models), then restart `querywarden serve`.");
        json(ctx, 200, out);
    }

    volatile PolicyEditor editor = null;

    volatile ModelSwitch modelSwitch = null;

    volatile Runnable applyNow = () -> { };

    ModelSettings currentModels() {
        return modelSwitch != null ? modelSwitch.current() : models;
    }

    /**
     * What this person may change: on the page that only runs on this computer, everything; on a shared
     * page, reviewers may change definitions, metrics, examples, clarifying questions and limits, while
     * the rules about what data can be seen and the models stay with the computer's owner.
     */
    Set<String> editableKeys(Context ctx) {
        if (editor == null) return Set.of();
        if (!web.options.sharing()) {
            Set<String> all = new java.util.TreeSet<>(PolicyEditor.CONTENT_KEYS);
            all.addAll(PolicyEditor.RULE_KEYS);
            return all;
        }
        return web.isReviewer(ctx) ? PolicyEditor.CONTENT_KEYS : Set.of();
    }

    boolean modelsEditable() {
        return modelSwitch != null && !web.options.sharing();
    }

    void editableSettings(Context ctx) throws Exception {
        Set<String> keys = editableKeys(ctx);
        if (keys.isEmpty()) {
            json(ctx, 403, failed(editor == null ? "Settings can't be changed here." : "Only reviewers can change settings."));
            return;
        }
        String text = java.nio.file.Files.readString(editor.file());
        Policy current = currentPolicy(text);
        var values = PolicyEditor.values(current);
        values.retain(keys);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("file", editor.file().getFileName().toString());
        out.put("editable", keys);
        out.put("values", values);
        out.put("backups", editor.backupCount());
        out.put("models_editable", modelsEditable());
        if (modelsEditable()) {
            ModelSettings m = modelSwitch.current();
            Map<String, Object> mv = new LinkedHashMap<>(m.pageValues());
            mv.put("saved_on_page", modelSwitch.savedOnPage());
            out.put("models", mv);
            out.put("model_choices", List.of("claude-sonnet-5-5", "claude-opus-5-5", "claude-haiku-5-5", "claude-fable-5-2",
                    "claude-opus-5", "claude-sonnet-5"));
            out.put("efforts", List.of("low", "medium", "high", "xhigh", "max"));
        }
        if (keys.contains("allowed_tables")) out.put("tables", tablesInSchema(current.schema()));
        json(ctx, 200, out);
    }

    /** The policy as the file says now (the runtime's copy if the file is broken). */
    Policy currentPolicy(String text) {
        try {
            return Policy.parse(text, editor.file().getFileName().toString());
        } catch (Policy.PolicyException e) {
            return web.runtime.get().policy();
        }
    }

    /** Every table and view in the schema with its column names, allowed or not (names only, no data). */
    List<Map<String, Object>> tablesInSchema(String schema) {
        List<Map<String, Object>> out = new ArrayList<>();
        String sql = """
                SELECT c.relname, a.attname FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
                WHERE n.nspname = ? AND c.relkind IN ('r', 'v', 'm', 'p')
                ORDER BY c.relname, a.attnum""";
        try (var c = web.agentConnections.getConnection(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            Map<String, List<String>> cols = new LinkedHashMap<>();
            try (var rs = ps.executeQuery()) {
                while (rs.next()) cols.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
            }
            cols.forEach((t, cs) -> out.add(Map.of("name", t, "columns", cs)));
        } catch (java.sql.SQLException e) {
            System.err.println("web: couldn't list the tables of " + schema + ": " + e.getMessage());
        }
        return out;
    }

    void changeSettings(Context ctx, boolean save) throws Exception {
        Set<String> keys = editableKeys(ctx);
        if (keys.isEmpty()) { json(ctx, 403, failed("Only reviewers can change settings.")); return; }
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        if (!web.allow(limitKey(ctx))) { json(ctx, 429, failed("Too many requests. Please wait a moment.")); return; }
        String text = java.nio.file.Files.readString(editor.file());
        Policy current = currentPolicy(text);
        PolicyEditor.Edit edit;
        List<PolicyEditor.Change> modelChanges = new ArrayList<>();
        Map<String, String> wantModels = new LinkedHashMap<>();
        try {
            edit = PolicyEditor.apply(text, current, b.has("policy") ? b.get("policy") : JSON.createObjectNode(), keys);
            JsonNode m = b.get("models");
            if (m != null && !m.isNull()) {
                if (!modelsEditable()) throw new IllegalArgumentException("Models can only be changed on the computer QueryWarden runs on.");
                ModelSettings now = modelSwitch.current();
                for (var e : now.pageValues().entrySet()) {
                    String k = e.getKey(), was = e.getValue();
                    String v = m.path(k).asText("").strip();
                    if (!v.isEmpty() && !v.equals(was)) {
                        wantModels.put(k, v);
                        modelChanges.add(new PolicyEditor.Change("models", k.replace('_', ' ') + ": " + was + " → " + v, false));
                    }
                }
                if (!wantModels.isEmpty()) now.with(wantModels);   // check before saving anything
            }
        } catch (Policy.PolicyException | IllegalArgumentException e) {
            json(ctx, 200, Map.of("status", "invalid", "message", e.getMessage()));
            return;
        }
        List<PolicyEditor.Change> all = new ArrayList<>(edit.changes());
        all.addAll(modelChanges);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changes", all.stream().map(c -> Map.of("key", c.key(), "text", c.text(), "widens", c.widens())).toList());
        out.put("needs_confirm", edit.widens());
        out.put("grants_note", edit.touchesRules()
                ? "The database user's permissions don't change by themselves: run `querywarden grants` and apply the SQL, "
                        + "then `querywarden doctor` to check." : "");
        if (!save || all.isEmpty()) {
            out.put("status", all.isEmpty() ? "unchanged" : "ok");
            json(ctx, 200, out);
            return;
        }
        if (edit.widens() && !b.path("confirm").asBoolean(false)) {
            out.put("status", "confirm");
            out.put("message", "These changes let more data be seen or leave this computer. Confirm to save them.");
            json(ctx, 200, out);
            return;
        }
        if (!edit.changes().isEmpty()) out.put("backup", editor.save(edit, who(ctx)));
        if (!wantModels.isEmpty()) modelSwitch.save(wantModels);
        applyNow.run();
        out.put("status", "ok");
        json(ctx, 200, out);
    }

    void undoSettings(Context ctx) throws Exception {
        if (editableKeys(ctx).isEmpty()) { json(ctx, 403, failed("Only reviewers can change settings.")); return; }
        // a backup may differ in any section, rules included, so only the computer's owner can restore one
        if (web.options.sharing()) { json(ctx, 403, failed("Undo is only available on the computer QueryWarden runs on.")); return; }
        try {
            String text = java.nio.file.Files.readString(editor.file());
            var changes = editor.undo(who(ctx), currentPolicy(text));
            applyNow.run();
            json(ctx, 200, Map.of("status", "ok", "changes",
                    changes.stream().map(c -> Map.of("key", c.key(), "text", c.text(), "widens", c.widens())).toList()));
        } catch (IllegalStateException | Policy.PolicyException e) {
            json(ctx, 200, Map.of("status", "invalid", "message", e.getMessage()));
        }
    }
}
