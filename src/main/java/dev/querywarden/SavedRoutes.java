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

/** Saved questions and their alerts on the web page ({@code /api/saved…}); see {@link SavedScheduler}. */
final class SavedRoutes {

    private final WebServer web;

    SavedRoutes(WebServer web) {
        this.web = web;
    }

    volatile SavedScheduler saved = null;

    void listSaved(Context ctx) {
        if (saved == null) { json(ctx, 404, failed("Saved questions are turned off.")); return; }
        String me = who(ctx);
        boolean reviewer = web.isReviewer(ctx);
        List<Map<String, Object>> items = new ArrayList<>();
        for (var s : saved.store().list()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id());
            m.put("name", s.name());
            m.put("question", s.question());
            m.put("sql", s.sql());
            m.put("owner", s.owner());
            m.put("created", s.created());
            m.put("schedule", s.schedule());
            m.put("alert", s.alert() == null ? null : s.alert().describe());
            m.put("last_run", s.lastRun());
            m.put("last_status", s.lastStatus());
            m.put("last_value", s.lastValue());
            m.put("alerting", s.alerting());
            m.put("last_message", s.lastMessage());
            m.put("can_remove", reviewer || s.owner().equals(me));
            items.add(m);
        }
        List<Map<String, Object>> alerts = new ArrayList<>();
        for (var a : saved.recentAlerts(20))
            alerts.add(Map.of("at", a.at(), "saved_id", a.savedId(), "name", a.name(), "message", a.message()));
        json(ctx, 200, Map.of("saved", items, "alerts", alerts, "webhook", saved.webhookConfigured()));
    }

    void addSaved(Context ctx) throws Exception {
        if (saved == null) { json(ctx, 404, failed("Saved questions are turned off.")); return; }
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        if (!web.allow(limitKey(ctx))) { json(ctx, 429, failed("Too many requests. Please wait a moment.")); return; }
        WebServer.Runtime rt = web.runtime.get();
        String question, sql, name, schedule;
        SavedQuestions.Alert alert = null;
        try {
            question = text(b, "question", rt.policy().maxQuestionChars());
            sql = text(b, "sql", rt.policy().maxSqlChars());
            name = text(b, "name", SavedQuestions.MAX_NAME_CHARS);
            schedule = text(b, "schedule", 40);
            JsonNode a = b.get("alert");
            if (a != null && !a.isNull()) {
                if (!a.isObject()) throw new IllegalArgumentException("alert");
                JsonNode v = a.get("value");
                if (v != null && !v.isNull() && !v.isNumber()) throw new IllegalArgumentException("The alert value must be a number.");
                alert = new SavedQuestions.Alert(text(a, "column", 63), text(a, "op", 10),
                        v == null || v.isNull() ? null : v.asDouble());
            }
            if (question.isBlank() || sql.isBlank()) throw new IllegalArgumentException("A saved question needs a question and its SQL.");
            schedule = SavedQuestions.Schedule.normalise(schedule);
        } catch (IllegalArgumentException e) {
            String m = e.getMessage();
            json(ctx, 400, failed(m != null && m.contains(" ") ? m : "Saving needs a question, its SQL and a valid schedule."));
            return;
        }
        try {
            new SqlValidator(rt.policy()).validate(sql);   // the same checks as every query; checked again on each run
        } catch (SqlValidator.ValidationException e) {
            json(ctx, 200, Map.of("status", "rejected", "message", e.getMessage()));
            return;
        }
        var s = saved.store().add(name, question, sql, who(ctx), schedule, alert);
        json(ctx, 200, Map.of("status", "ok", "id", s.id(), "schedule", s.schedule()));
    }

    /** Runs a saved question now, for the dashboard. Doesn't change its alert state (only scheduled runs do). */
    void runSaved(Context ctx) throws Exception {
        if (saved == null) { json(ctx, 404, failed("Saved questions are turned off.")); return; }
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        if (!web.allow(limitKey(ctx))) { json(ctx, 429, failed("Too many requests. Please wait a moment.")); return; }
        String id = b.path("id").asText("");
        var s = saved.store().get(id);
        if (s.isEmpty()) { json(ctx, 404, failed("That saved question no longer exists.")); return; }
        long start = System.nanoTime();
        var r = web.runtime.get().agent().runSaved(s.get().question(), s.get().sql(), client(ctx), signedIn(ctx));
        Map<String, Object> out = new LinkedHashMap<>(toJson(r, (System.nanoTime() - start) / 1_000_000));
        out.put("id", id);
        json(ctx, 200, out);
    }

    void removeSaved(Context ctx) throws Exception {
        if (saved == null) { json(ctx, 404, failed("Saved questions are turned off.")); return; }
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        var s = saved.store().get(b.path("id").asText(""));
        if (s.isEmpty()) { json(ctx, 404, failed("That saved question no longer exists.")); return; }
        if (!web.isReviewer(ctx) && !s.get().owner().equals(who(ctx))) {
            json(ctx, 403, failed("Only the person who saved it, or a reviewer, can remove it."));
            return;
        }
        saved.store().remove(s.get().id());
        json(ctx, 200, Map.of("status", "ok"));
    }
}
