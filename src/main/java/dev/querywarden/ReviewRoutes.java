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

/** "Correct" / "Wrong" feedback and the reviewers' panel: verified answers ({@code /api/feedback}, {@code /api/review…}). */
final class ReviewRoutes {

    private final WebServer web;

    ReviewRoutes(WebServer web) {
        this.web = web;
    }

    volatile FeedbackStore feedback = null;

    void giveFeedback(Context ctx) throws Exception {
        if (feedback == null) { json(ctx, 404, failed("Feedback is turned off.")); return; }
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        if (!web.allow(limitKey(ctx))) { json(ctx, 429, failed("Too many requests. Please wait a moment.")); return; }
        Policy policy = web.runtime.get().policy();
        try {
            String rating = text(b, "rating", 10);
            String question = text(b, "question", policy.maxQuestionChars());
            if (question.isBlank()) throw new IllegalArgumentException("question");
            var item = feedback.add(who(ctx), question, text(b, "interpreted_question", policy.maxQuestionChars()),
                    text(b, "sql", policy.maxSqlChars()), rating, text(b, "comment", FeedbackStore.MAX_COMMENT_CHARS));
            json(ctx, 200, Map.of("status", "ok", "id", item.id()));
        } catch (IllegalArgumentException e) {
            json(ctx, 400, failed("Feedback needs a question and a rating of up or down."));
        }
    }

    boolean requireReviewer(Context ctx) {
        if (web.isReviewer(ctx)) return true;
        json(ctx, 403, failed("Only reviewers can do this."));
        return false;
    }

    void review(Context ctx) throws Exception {
        if (!requireReviewer(ctx)) return;
        WebServer.Runtime rt = web.runtime.get();
        List<Map<String, Object>> open = new ArrayList<>();
        if (feedback != null) {
            for (var i : feedback.open()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", i.id());
                m.put("at", i.at());
                m.put("user", i.user());
                m.put("question", i.question());
                m.put("interpreted_question", i.interpreted());
                m.put("sql", i.sql());
                m.put("rating", i.rating());
                m.put("comment", i.comment());
                open.add(m);
            }
        }
        List<Map<String, Object>> verified = new ArrayList<>();
        if (rt.verified() != null) {
            for (var a : rt.verified().list()) {
                verified.add(Map.of("id", a.id(), "question", a.question(), "sql", a.sql(), "verified_by", a.verifiedBy(),
                        "verified_at", a.verifiedAt(), "notes", a.notes()));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feedback", open);
        out.put("verified", verified);
        out.put("verified_file", rt.verified() == null ? null : rt.verified().file().getFileName().toString());
        json(ctx, 200, out);
    }

    /** Runs SQL through the usual checks and the read-only user, for reviewers editing an answer. */
    void trySql(Context ctx) throws Exception {
        if (!requireReviewer(ctx)) return;
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        WebServer.Runtime rt = web.runtime.get();
        try {
            var vq = new SqlValidator(rt.policy()).validate(text(b, "sql", rt.policy().maxSqlChars()));
            var qr = new SafeExecutor(web.agentConnections, rt.policy()).execute(vq.sql(), signedIn(ctx));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "ok");
            out.put("sql", vq.sql());
            out.put("columns", qr.columns());
            out.put("rows", qr.rows().subList(0, Math.min(20, qr.rows().size())));
            out.put("row_count", qr.rows().size());
            json(ctx, 200, out);
        } catch (SqlValidator.ValidationException | SafeExecutor.ExecutionException e) {
            json(ctx, 200, Map.of("status", "rejected", "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            json(ctx, 400, failed("SQL is missing or too long."));
        }
    }

    /** Saves a question and its SQL as verified (after checking that the SQL passes and runs). */
    void verify(Context ctx) throws Exception {
        if (!requireReviewer(ctx)) return;
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        WebServer.Runtime rt = web.runtime.get();
        if (rt.verified() == null) { json(ctx, 404, failed("Verified answers aren't available here.")); return; }
        try {
            String question = text(b, "question", rt.policy().maxQuestionChars());
            String sql = text(b, "sql", rt.policy().maxSqlChars());
            if (question.isBlank() || sql.isBlank()) throw new IllegalArgumentException();
            var vq = new SqlValidator(rt.policy()).validate(sql);
            new SafeExecutor(web.agentConnections, rt.policy()).execute(vq.sql(), signedIn(ctx));
            var saved = rt.verified().add(question, sql, who(ctx), text(b, "notes", 500));
            String fid = text(b, "feedback_id", 40);
            if (!fid.isBlank() && feedback != null) feedback.resolve(fid, "verified", who(ctx));
            json(ctx, 200, Map.of("status", "ok", "id", saved.id()));
        } catch (SqlValidator.ValidationException | SafeExecutor.ExecutionException e) {
            json(ctx, 200, Map.of("status", "rejected", "message", "Not saved: " + e.getMessage()));
        } catch (IllegalArgumentException e) {
            json(ctx, 400, failed("A verified answer needs a question and its SQL."));
        }
    }

    void dismiss(Context ctx) throws Exception {
        if (!requireReviewer(ctx)) return;
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        boolean ok = feedback != null && feedback.resolve(text(b, "feedback_id", 40), "dismissed", who(ctx));
        json(ctx, ok ? 200 : 404, ok ? Map.of("status", "ok") : failed("No such feedback."));
    }

    void removeVerified(Context ctx) throws Exception {
        if (!requireReviewer(ctx)) return;
        JsonNode b = jsonBody(ctx);
        if (b == null) return;
        WebServer.Runtime rt = web.runtime.get();
        boolean ok = rt.verified() != null && rt.verified().remove(text(b, "id", 40));
        json(ctx, ok ? 200 : 404, ok ? Map.of("status", "ok") : failed("No such verified answer."));
    }
}
