package dev.querywarden;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * QueryWarden as an MCP server (Model Context Protocol), so AI assistants such as Claude Desktop or
 * Claude Code can query the database through exactly the same checks as the web page.
 *
 * <p>It speaks JSON-RPC 2.0 over stdin/stdout, one message per line (the MCP "stdio" transport), and
 * offers five tools: ask a question, run SQL the assistant wrote, describe the data, and list or run
 * saved questions. Every query is checked by {@link SqlValidator}, runs as the read-only database user
 * and is masked and audited (client {@code mcp}). Result rows reach the assistant only when the
 * policy allows sharing results with AI ({@code share_results_with_ai: true}); otherwise the
 * assistant gets the SQL, the columns and the row count.
 */
public final class McpServer {

    static final List<String> PROTOCOL_VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    static final int MAX_ROWS_IN_TEXT = 50;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final QueryWardenAgent agent;
    private final Policy policy;
    private final String schemaText;
    private final SavedQuestions saved;
    private final boolean aiAvailable;

    /**
     * @param aiAvailable false when no Anthropic API key is set: {@code ask_question} then explains that,
     *                    while {@code run_sql} and the other tools still work
     */
    public McpServer(QueryWardenAgent agent, Policy policy, String schemaText, SavedQuestions saved, boolean aiAvailable) {
        this.agent = agent;
        this.policy = policy;
        this.schemaText = schemaText;
        this.saved = saved;
        this.aiAvailable = aiAvailable;
    }

    /** Reads requests from {@code in} until it closes, writing one response line per request to {@code out}. */
    public void serve(InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        PrintStream writer = new PrintStream(out, true, StandardCharsets.UTF_8);
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) continue;
            JsonNode reply = handleLine(line);
            if (reply != null) writer.println(JSON.writeValueAsString(reply));
        }
    }

    /** One incoming line → the reply, or null for notifications (which get none). */
    JsonNode handleLine(String line) {
        JsonNode msg;
        try {
            msg = JSON.readTree(line);
        } catch (IOException e) {
            return error(null, -32700, "Parse error: not valid JSON.");
        }
        if (msg == null || !msg.isObject()) return error(null, -32600, "Invalid request.");
        JsonNode id = msg.get("id");
        String method = msg.path("method").asText("");
        if (id == null || id.isNull()) return null;   // a notification, e.g. notifications/initialized
        try {
            return switch (method) {
                case "initialize" -> result(id, initialize(msg.path("params")));
                case "ping" -> result(id, JSON.createObjectNode());
                case "tools/list" -> result(id, toolList());
                case "tools/call" -> result(id, callTool(msg.path("params")));
                default -> error(id, -32601, "Method not found: " + method);
            };
        } catch (IllegalArgumentException e) {
            return error(id, -32602, e.getMessage());
        } catch (RuntimeException e) {
            System.err.println("mcp: " + method + " failed: " + e);
            return error(id, -32603, "Internal error.");
        }
    }

    private ObjectNode initialize(JsonNode params) {
        String asked = params.path("protocolVersion").asText("");
        ObjectNode r = JSON.createObjectNode();
        r.put("protocolVersion", PROTOCOL_VERSIONS.contains(asked) ? asked : PROTOCOL_VERSIONS.get(0));
        r.putObject("capabilities").putObject("tools").put("listChanged", false);
        ObjectNode info = r.putObject("serverInfo");
        info.put("name", "querywarden");
        info.put("title", "QueryWarden");
        info.put("version", "0.1.0");
        r.put("instructions", "Read-only access to a PostgreSQL database through QueryWarden's guardrails. "
                + "Call describe_data first to see the tables and columns you may use. Use ask_question for "
                + "plain-English questions, or run_sql to run your own SELECT. Every query is checked, runs "
                + "read-only, and restricted columns are blocked or masked; a refusal is final, don't try to work around it.");
        return r;
    }

    // ------------------------------------------------------------------ tools

    private ObjectNode toolList() {
        ObjectNode r = JSON.createObjectNode();
        ArrayNode tools = r.putArray("tools");
        tools.add(tool("ask_question", "Ask a question about the data in plain English. QueryWarden writes the SQL "
                        + "with Claude, checks it, runs it read-only and returns the answer, the SQL and the rows. It may "
                        + "instead ask which reading you mean (with choices): then call again with the question and the "
                        + "chosen reading, and already_clarified set to true.",
                props(Map.of(
                        "question", stringProp("The question, e.g. \"Revenue per month in 2025\"."),
                        "already_clarified", boolProp("True when the question already includes the reading chosen "
                                + "after a clarifying question, so it is answered without asking again."))),
                List.of("question"), true));
        tools.add(tool("run_sql", "Run one read-only SELECT that you wrote, through QueryWarden's checks (allowed "
                        + "tables and columns only, no dangerous functions, a row limit added). Use describe_data first. "
                        + "If the SQL is refused, the reason is returned; correct the query rather than working around it.",
                props(Map.of("sql", stringProp("One PostgreSQL SELECT statement."))), List.of("sql"), true));
        tools.add(tool("describe_data", "The tables and columns you may query, with business definitions and "
                        + "metrics (exact SQL for measures such as revenue). Read this before writing SQL.",
                props(Map.of()), List.of(), true));
        tools.add(tool("list_saved_questions", "Questions people saved on QueryWarden's dashboard, with their "
                        + "schedules and alerts.", props(Map.of()), List.of(), true));
        tools.add(tool("run_saved_question", "Run a saved question by its id (from list_saved_questions). Runs its "
                        + "checked SQL again; no AI call.",
                props(Map.of("id", stringProp("The saved question's id, e.g. s_1a2b3c4d5e."))), List.of("id"), true));
        return r;
    }

    private ObjectNode callTool(JsonNode params) {
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");
        return switch (name) {
            case "ask_question" -> askQuestion(text(args, "question"), args.path("already_clarified").asBoolean(false));
            case "run_sql" -> fromResult(agent.runSql(text(args, "sql"), "mcp"), true);
            case "describe_data" -> textResult(describeData(), false);
            case "list_saved_questions" -> listSaved();
            case "run_saved_question" -> runSaved(text(args, "id"));
            default -> throw new IllegalArgumentException("Unknown tool: " + name);
        };
    }

    private ObjectNode askQuestion(String question, boolean clarified) {
        if (!aiAvailable)
            return textResult("ask_question needs Claude, but ANTHROPIC_API_KEY isn't set for the QueryWarden MCP "
                    + "server. Use run_sql with your own SELECT instead (describe_data shows the tables), or set the "
                    + "key in the server's environment.", true);
        QueryWardenAgent.Result r = agent.ask(question, "mcp", p -> { }, List.of(), !clarified);
        if (r.status() == QueryWardenAgent.Status.CLARIFY) {
            StringBuilder sb = new StringBuilder("QueryWarden needs to know which reading is meant: ")
                    .append(r.message()).append("\nChoices:\n");
            for (String o : r.clarifyOptions()) sb.append("- ").append(o).append('\n');
            sb.append("Ask the user (or pick the obvious one), then call ask_question again with question \"")
                    .append(question).append(" — <choice>\" and already_clarified: true.");
            ObjectNode out = textResult(sb.toString(), false);
            ObjectNode sc = out.putObject("structuredContent");
            sc.put("status", "clarify");
            sc.put("clarifying_question", r.message());
            sc.set("options", JSON.valueToTree(r.clarifyOptions()));
            return out;
        }
        return fromResult(r, false);
    }

    private ObjectNode runSaved(String id) {
        var s = saved == null ? java.util.Optional.<SavedQuestions.Saved>empty() : saved.get(id);
        if (s.isEmpty()) return textResult("No saved question with id " + id + ". Call list_saved_questions for the ids.", true);
        return fromResult(agent.runSaved(s.get().question(), s.get().sql(), "mcp"), false);
    }

    private ObjectNode listSaved() {
        if (saved == null || saved.list().isEmpty()) return textResult("There are no saved questions.", false);
        StringBuilder sb = new StringBuilder();
        for (var s : saved.list()) {
            sb.append("- ").append(s.id()).append(": ").append(s.name());
            if (!s.schedule().isEmpty()) sb.append(" (runs ").append(s.schedule()).append(')');
            if (s.alert() != null) sb.append(", alert when ").append(s.alert().describe());
            if (s.alerting()) sb.append(" [ALERTING: ").append(s.lastMessage()).append(']');
            sb.append('\n');
        }
        return textResult(sb.toString().strip(), false);
    }

    String describeData() {
        StringBuilder sb = new StringBuilder("Schema \"").append(policy.schema()).append("\" (PostgreSQL). Only these tables and "
                + "columns can be queried; anything else is refused.\n\n").append(schemaText);
        if (!policy.definitions().isEmpty())
            sb.append("\n\nBusiness definitions (apply them when a question uses the term):\n").append(policy.definitionsText());
        if (!policy.metrics().isEmpty())
            sb.append("\n\nMetrics (use exactly this SQL for these measures):\n").append(policy.metricsText());
        if (!policy.maskedColumns().isEmpty())
            sb.append("\n\nColumns shown as *** in results: ").append(String.join(", ", new java.util.TreeSet<>(policy.maskedColumns())));
        sb.append("\n\nLimits: at most ").append(policy.maxRows()).append(" rows per query, ")
                .append(policy.timeoutMillis()).append(" ms per query, ").append(policy.maxJoins()).append(" joins.");
        return sb.toString();
    }

    /** The answer as text (and structured content). {@code fromAssistant}: the SQL came from the MCP client. */
    ObjectNode fromResult(QueryWardenAgent.Result r, boolean fromAssistant) {
        if (r.status() != QueryWardenAgent.Status.OK) {
            String why = switch (r.status()) {
                case BLOCKED -> fromAssistant ? "" : "Blocked: ";
                case UNANSWERABLE -> "Not answered: ";
                default -> "Failed: ";
            };
            return textResult(why + r.message(), true);
        }
        SafeExecutor.QueryResult q = r.result();
        boolean share = policy.shareResultsWithAi();
        StringBuilder sb = new StringBuilder();
        if (r.verified() != null && "same".equals(r.verified().kind())) sb.append("Verified answer (checked SQL).\n");
        if (!fromAssistant && r.explanation() != null && !r.explanation().isBlank()) sb.append(r.explanation()).append("\n\n");
        sb.append("SQL that ran:\n").append(r.sql()).append("\n\n");
        sb.append(q.rows().size()).append(q.rows().size() == 1 ? " row" : " rows").append(q.truncated() ? " (cut off at the row limit)" : "").append(".\n");
        if (share) {
            sb.append(markdownTable(q));
        } else {
            sb.append("Columns: ").append(String.join(", ", q.columns())).append("\n")
              .append("The rows aren't shared: this QueryWarden policy keeps results away from AI assistants "
                      + "(share_results_with_ai: false). The user can see them in QueryWarden itself.");
        }
        for (String w : r.warnings()) sb.append("\nNote: ").append(w);
        ObjectNode out = textResult(sb.toString().strip(), false);
        ObjectNode sc = out.putObject("structuredContent");
        sc.put("status", "ok");
        sc.put("sql", r.sql());
        sc.set("columns", JSON.valueToTree(q.columns()));
        sc.put("row_count", q.rows().size());
        sc.put("truncated", q.truncated());
        if (share) sc.set("rows", JSON.valueToTree(q.rows()));
        return out;
    }

    static String markdownTable(SafeExecutor.QueryResult q) {
        if (q.rows().isEmpty()) return "(no rows)";
        StringBuilder sb = new StringBuilder("| ");
        sb.append(String.join(" | ", q.columns().stream().map(McpServer::cell).toList())).append(" |\n|");
        q.columns().forEach(c -> sb.append("---|"));
        sb.append('\n');
        List<List<Object>> rows = q.rows();
        for (int i = 0; i < Math.min(rows.size(), MAX_ROWS_IN_TEXT); i++) {
            List<String> cells = new ArrayList<>();
            for (Object v : rows.get(i)) cells.add(cell(v == null ? "" : String.valueOf(v)));
            sb.append("| ").append(String.join(" | ", cells)).append(" |\n");
        }
        if (rows.size() > MAX_ROWS_IN_TEXT)
            sb.append("(").append(rows.size() - MAX_ROWS_IN_TEXT).append(" more rows in structuredContent)\n");
        return sb.toString();
    }

    private static String cell(String s) {
        return s.replace("|", "\\|").replace("\n", " ");
    }

    // ------------------------------------------------------------------ JSON helpers

    private static ObjectNode tool(String name, String description, ObjectNode properties, List<String> required, boolean readOnly) {
        ObjectNode t = JSON.createObjectNode();
        t.put("name", name);
        t.put("description", description);
        ObjectNode schema = t.putObject("inputSchema");
        schema.put("type", "object");
        schema.set("properties", properties);
        schema.set("required", JSON.valueToTree(required));
        schema.put("additionalProperties", false);
        ObjectNode ann = t.putObject("annotations");
        ann.put("readOnlyHint", readOnly);
        ann.put("destructiveHint", false);
        ann.put("openWorldHint", false);
        return t;
    }

    private static ObjectNode props(Map<String, ObjectNode> p) {
        ObjectNode o = JSON.createObjectNode();
        new java.util.TreeMap<>(p).forEach(o::set);
        return o;
    }

    private static ObjectNode stringProp(String description) {
        ObjectNode o = JSON.createObjectNode();
        o.put("type", "string");
        o.put("description", description);
        return o;
    }

    private static ObjectNode boolProp(String description) {
        ObjectNode o = JSON.createObjectNode();
        o.put("type", "boolean");
        o.put("description", description);
        return o;
    }

    private static String text(JsonNode args, String key) {
        JsonNode n = args.get(key);
        if (n == null || !n.isTextual() || n.asText().isBlank()) throw new IllegalArgumentException("'" + key + "' is required.");
        return n.asText();
    }

    static ObjectNode textResult(String text, boolean isError) {
        ObjectNode r = JSON.createObjectNode();
        ObjectNode c = r.putArray("content").addObject();
        c.put("type", "text");
        c.put("text", text);
        r.put("isError", isError);
        return r;
    }

    private static ObjectNode result(JsonNode id, JsonNode result) {
        ObjectNode r = JSON.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", id);
        r.set("result", result);
        return r;
    }

    private static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode r = JSON.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", id == null ? JSON.nullNode() : id);
        ObjectNode e = r.putObject("error");
        e.put("code", code);
        e.put("message", message);
        return r;
    }

    static final Set<String> TOOL_NAMES = Set.of("ask_question", "run_sql", "describe_data", "list_saved_questions", "run_saved_question");
}
